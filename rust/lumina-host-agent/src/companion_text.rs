//! Clipboard-based text insertion: newlines remain text, never Return events.
use std::io::Write;
use std::process::{Command, Stdio};

pub(super) fn validate(text: Option<&str>) -> Result<&str, String> {
    text.filter(|value| !value.is_empty() && value.len() <= 16 * 1024 && !value.contains('\0'))
        .ok_or_else(|| "Paste requires 1–16384 bytes of text without NUL characters".into())
}

pub(super) fn copy(text: &str) -> Result<(), String> {
    // Shift+Insert is supported by Linux terminals and ordinary text fields.
    // Set both selections because applications differ in which it reads.
    for primary in [false, true] {
        let mut command = Command::new("timeout");
        command.args([
            "--kill-after=1",
            "2",
            "wl-copy",
            "--type",
            "text/plain;charset=utf-8",
        ]);
        if primary {
            command.arg("--primary");
        }
        let mut child = command
            .stdin(Stdio::piped())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn()
            .map_err(|_| "Could not start Wayland clipboard".to_owned())?;
        child
            .stdin
            .take()
            .ok_or("Clipboard input unavailable")?
            .write_all(text.as_bytes())
            .map_err(|_| "Could not write clipboard text")?;
        if !child
            .wait()
            .map_err(|_| "Could not wait for clipboard")?
            .success()
        {
            return Err("Wayland clipboard did not accept the text".into());
        }
    }
    Ok(())
}

pub(super) fn command(lua: bool) -> &'static str {
    if lua {
        r#"dispatch hl.dsp.send_shortcut({ mods = "SHIFT", key = "Insert", window = "activewindow" })"#
    } else {
        "dispatch sendshortcut SHIFT,Insert,activewindow"
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn preserves_newlines_and_unicode_as_clipboard_data() {
        let value = "Olá\n世界\n";
        assert_eq!(validate(Some(value)).unwrap(), value);
        assert!(!command(true).contains("Return"));
        assert!(!command(false).contains("Return"));
    }
    #[test]
    fn bounds_input_and_rejects_nul() {
        assert!(validate(None).is_err());
        assert!(validate(Some("")).is_err());
        assert!(validate(Some("a\0b")).is_err());
        assert!(validate(Some(&"x".repeat(16385))).is_err());
    }
}
