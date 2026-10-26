//! Launch metadata for the already configured, installed CLI agent. Selecting
//! or installing a default remains an administrative menu operation.
use std::{
    io::Read,
    path::{Path, PathBuf},
};

pub(super) const LAUNCHER: &str = "/usr/share/omarchy/bin/omarchy-agent";

#[derive(Debug, PartialEq, Eq)]
pub(super) struct AgentEntry {
    pub launch_id: String,
    pub label: String,
}

pub(super) fn current(available: impl Fn(&str) -> bool) -> Option<AgentEntry> {
    let home = std::env::var_os("HOME")?;
    read_current(
        &Path::new(&home).join(".config/omarchy/defaults/agent"),
        |program| {
            if program == LAUNCHER {
                available(program)
            } else {
                installed_agent(program)
            }
        },
    )
}

fn installed_agent(agent: &str) -> bool {
    let candidate = std::env::var_os("PATH")
        .into_iter()
        .flat_map(|value| std::env::split_paths(&value).collect::<Vec<_>>())
        .map(|dir| dir.join(agent))
        .find(|path| executable(path));
    candidate.is_some_and(|path| {
        installed_candidate(&path, || {
            // `which` resolves an installed tool without invoking its bootstrap
            // wrapper or changing mise's installed/default tools. local_output
            // bounds the subprocess lifetime and output.
            let output = super::local_output("mise", &["which", agent])?;
            let output = output.trim();
            (output.len() <= 4096 && !output.contains('\n')).then(|| PathBuf::from(output))
        })
    })
}

fn installed_candidate(path: &Path, resolve_mise: impl FnOnce() -> Option<PathBuf>) -> bool {
    if !executable(path) {
        return false;
    }
    if !mise_managed(path) {
        return true;
    }
    resolve_mise().is_some_and(|resolved| {
        resolved.is_absolute() && executable(&resolved) && !mise_managed(&resolved)
    })
}

fn executable(path: &Path) -> bool {
    let Ok(metadata) = std::fs::metadata(path) else {
        return false;
    };
    if !metadata.is_file() {
        return false;
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        metadata.permissions().mode() & 0o111 != 0
    }
    #[cfg(not(unix))]
    {
        true
    }
}

fn mise_managed(path: &Path) -> bool {
    if std::fs::canonicalize(path)
        .ok()
        .is_some_and(|p| p.file_name().is_some_and(|n| n == "mise"))
    {
        return true;
    }
    let mut prefix = Vec::new();
    if let Ok(file) = std::fs::File::open(path) {
        let _ = file.take(16 * 1024).read_to_end(&mut prefix);
    }
    String::from_utf8_lossy(&prefix).lines().any(|line| {
        let line = line.trim_start();
        line.starts_with("mise use ")
            && line
                .split_whitespace()
                .any(|arg| arg == "-g" || arg == "--global")
    })
}

fn read_current(path: &Path, available: impl Fn(&str) -> bool) -> Option<AgentEntry> {
    let mut raw = String::new();
    std::fs::File::open(path)
        .ok()?
        .take(65)
        .read_to_string(&mut raw)
        .ok()?;
    entry(&raw, available)
}

fn entry(raw: &str, available: impl Fn(&str) -> bool) -> Option<AgentEntry> {
    if raw.len() > 64 {
        return None;
    }
    let agent = raw.trim();
    let label = match agent {
        "pi" => "Pi",
        "omp" => "Oh My Pi",
        "opencode" => "OpenCode",
        "claude" => "Claude Code",
        "codex" => "Codex",
        "grok" => "Grok",
        "gemini" => "Gemini",
        "openclaw" => "OpenClaw",
        "hermes" => "Hermes",
        "copilot" => "GitHub Copilot",
        "crush" => "Crush",
        "cursor-agent" => "Cursor CLI",
        "muse" => "Muse Code",
        _ => return None,
    };
    (available(agent) && available(LAUNCHER)).then(|| AgentEntry {
        launch_id: format!("agent:{agent}"),
        label: label.into(),
    })
}

pub(super) fn matches(entry: Option<&AgentEntry>, launch_id: &str) -> bool {
    entry.is_some_and(|entry| entry.launch_id == launch_id)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[cfg(unix)]
    #[test]
    fn bootstrap_wrappers_and_mise_shims_require_an_installed_target() {
        use std::os::unix::{fs::symlink, fs::PermissionsExt};
        let root = std::env::temp_dir().join(format!(
            "lumina-agent-install-{}-{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        std::fs::create_dir(&root).unwrap();
        let write = |name: &str, content: &str| {
            let path = root.join(name);
            std::fs::write(&path, content).unwrap();
            std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o755)).unwrap();
            path
        };
        let wrapper = write(
            "grok-wrapper",
            "#!/bin/bash\nmise use -g --quiet npm:@xai-official/grok || exit 1\n",
        );
        let mise = write("mise", "mise binary fixture");
        let shim = root.join("grok-shim");
        symlink(&mise, &shim).unwrap();
        let custom = write("grok-custom", "#!/bin/sh\nexec /opt/my-grok\n");
        assert!(!installed_candidate(&wrapper, || None));
        assert!(!installed_candidate(&shim, || None));
        assert!(installed_candidate(&shim, || Some(custom.clone())));
        assert!(installed_candidate(&wrapper, || Some(custom.clone())));
        assert!(!installed_candidate(&shim, || Some(wrapper.clone())));
        assert!(!installed_candidate(&shim, || Some(
            root.join("removed-package")
        )));
        assert!(installed_candidate(&custom, || panic!(
            "custom executable must not query mise"
        )));
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn configured_installed_grok_has_separate_launch_identity() {
        let row = entry("grok\n", |_| true).unwrap();
        assert_eq!(row.label, "Grok");
        assert_eq!(row.launch_id, "agent:grok");
        assert!(matches(Some(&row), "agent:grok"));
        assert!(!matches(Some(&row), "setup.default.agent.grok"));
    }
    #[test]
    fn invocation_rereads_default_and_rejects_missing_or_oversized_state() {
        let path = std::env::temp_dir().join(format!(
            "lumina-agent-menu-{}-{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        assert!(read_current(&path, |_| true).is_none());
        std::fs::write(&path, "grok\n").unwrap();
        assert!(matches(
            read_current(&path, |_| true).as_ref(),
            "agent:grok"
        ));
        std::fs::write(&path, "codex\n").unwrap();
        assert!(!matches(
            read_current(&path, |_| true).as_ref(),
            "agent:grok"
        ));
        std::fs::write(&path, format!("grok{}", " ".repeat(65))).unwrap();
        assert!(read_current(&path, |_| true).is_none());
        std::fs::remove_file(path).unwrap();
    }

    #[test]
    fn missing_unconfigured_unknown_and_changed_agents_are_not_launchable() {
        assert!(entry("", |_| true).is_none());
        assert!(entry("grok; command", |_| true).is_none());
        assert!(entry("grok", |p| p != "grok").is_none());
        assert!(entry("grok", |p| p != LAUNCHER).is_none());
        let changed = entry("codex", |_| true).unwrap();
        assert!(!matches(Some(&changed), "agent:grok"));
        assert!(!matches(None, "agent:grok"));
    }
}
