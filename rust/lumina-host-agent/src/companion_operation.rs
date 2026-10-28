use lumina_core::companion::CompanionOperation;
use std::sync::{Mutex, OnceLock};

static OPERATION: OnceLock<Mutex<Option<CompanionOperation>>> = OnceLock::new();

fn state() -> &'static Mutex<Option<CompanionOperation>> {
    OPERATION.get_or_init(|| Mutex::new(None))
}

pub(crate) fn current() -> Option<CompanionOperation> {
    state().lock().ok().and_then(|value| value.clone())
}

#[cfg(target_os = "linux")]
pub(crate) fn start_fixed(
    program: &'static str,
    args: &[&str],
    label: &str,
    action_id: Option<&str>,
) -> Result<(), String> {
    use std::process::{Command, Stdio};
    let mut guard = state()
        .lock()
        .map_err(|_| "operation state unavailable".to_owned())?;
    ensure_idle(&guard)?;
    let mut child = Command::new(program)
        .args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
        .map_err(|error| format!("fixed operation unavailable: {error}"))?;
    *guard = Some(CompanionOperation {
        action_id: action_id.map(str::to_owned),
        label: label.to_owned(),
        status: "running".into(),
        message: None,
    });
    drop(guard);
    std::thread::spawn(move || {
        // Only bounded process status is retained. Command output may contain
        // credentials or arbitrary application text and never enters snapshots.
        let result = child
            .wait()
            .map(operation_exit_status)
            .unwrap_or_else(|_| ("failed", Some("operation could not be reaped".to_owned())));
        if let Ok(mut guard) = state().lock() {
            if let Some(operation) = guard.as_mut() {
                operation.status = result.0.into();
                operation.message = result.1;
            }
        }
    });
    Ok(())
}

#[cfg(not(target_os = "linux"))]
pub(crate) fn start_fixed(
    _program: &'static str,
    _args: &[&str],
    _label: &str,
    _action_id: Option<&str>,
) -> Result<(), String> {
    Err("companion operations are only supported on Linux".to_owned())
}

#[cfg(any(target_os = "linux", test))]
fn operation_exit_status(status: std::process::ExitStatus) -> (&'static str, Option<String>) {
    if status.success() {
        ("succeeded", None)
    } else {
        let message = status
            .code()
            .map(|code| format!("operation exited with status {code}"))
            .unwrap_or_else(|| "operation terminated by a signal".to_owned());
        ("failed", Some(message))
    }
}

fn ensure_idle(operation: &Option<CompanionOperation>) -> Result<(), String> {
    if operation
        .as_ref()
        .is_some_and(|operation| operation.status == "running")
    {
        Err("another companion operation is already running".into())
    } else {
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[cfg(unix)]
    #[test]
    fn failed_operation_keeps_bounded_exit_status_without_command_output() {
        use std::os::unix::process::ExitStatusExt;
        assert_eq!(
            operation_exit_status(std::process::ExitStatus::from_raw(7 << 8)),
            ("failed", Some("operation exited with status 7".to_owned()))
        );
        assert_eq!(
            operation_exit_status(std::process::ExitStatus::from_raw(0)),
            ("succeeded", None)
        );
        assert_eq!(
            operation_exit_status(std::process::ExitStatus::from_raw(9)),
            (
                "failed",
                Some("operation terminated by a signal".to_owned())
            )
        );
    }

    #[test]
    fn only_running_operation_blocks_next_command() {
        assert!(ensure_idle(&None).is_ok());
        for status in ["running", "succeeded", "failed"] {
            let operation = Some(CompanionOperation {
                action_id: None,
                label: "Theme".into(),
                status: status.into(),
                message: None,
            });
            assert_eq!(ensure_idle(&operation).is_err(), status == "running");
        }
    }
}
