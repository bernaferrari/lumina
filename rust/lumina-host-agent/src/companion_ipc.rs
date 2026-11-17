//! Bounded Hyprland IPC over the instance's command and event sockets.

use super::*;

#[cfg(target_os = "linux")]
pub(super) fn validate_target(target: Option<&str>) -> Result<String, String> {
    let target = target.ok_or_else(|| "action target is required".to_owned())?;
    if target.is_empty()
        || target.len() > 128
        || target
            .chars()
            .any(|c| c.is_control() || c.is_whitespace() || ";|&$`\\\"'".contains(c))
    {
        return Err("invalid action target".to_owned());
    }
    Ok(target.to_owned())
}

#[cfg(target_os = "linux")]
pub(super) fn ipc_socket() -> Result<PathBuf, String> {
    let runtime = std::env::var_os("XDG_RUNTIME_DIR")
        .ok_or_else(|| "XDG_RUNTIME_DIR is missing".to_owned())?;
    let instance = std::env::var_os("HYPRLAND_INSTANCE_SIGNATURE")
        .ok_or_else(|| "HYPRLAND_INSTANCE_SIGNATURE is missing".to_owned())?;
    Ok(PathBuf::from(runtime)
        .join("hypr")
        .join(instance)
        .join(".socket.sock"))
}

#[cfg(target_os = "linux")]
pub(super) fn ipc_event_socket() -> Result<PathBuf, String> {
    let runtime = std::env::var_os("XDG_RUNTIME_DIR")
        .ok_or_else(|| "XDG_RUNTIME_DIR is missing".to_owned())?;
    let instance = std::env::var_os("HYPRLAND_INSTANCE_SIGNATURE")
        .ok_or_else(|| "HYPRLAND_INSTANCE_SIGNATURE is missing".to_owned())?;
    Ok(PathBuf::from(runtime)
        .join("hypr")
        .join(instance)
        .join(".socket2.sock"))
}

#[cfg(target_os = "linux")]
pub(super) fn ipc_json(command: &str) -> Result<Value, String> {
    let bytes = ipc_command(&format!("j/{command}"))?;
    serde_json::from_slice(&bytes).map_err(|error| format!("invalid Hyprland JSON: {error}"))
}

#[cfg(target_os = "linux")]
pub(super) fn ipc_json_until(command: &str, deadline: Instant) -> Result<Value, String> {
    let bytes = ipc_command_until(&format!("j/{command}"), deadline)?;
    serde_json::from_slice(&bytes).map_err(|error| format!("invalid Hyprland JSON: {error}"))
}

#[cfg(target_os = "linux")]
pub(super) fn ipc_command(command: &str) -> Result<Vec<u8>, String> {
    ipc_command_until(command, Instant::now() + IPC_TIMEOUT)
}

#[cfg(target_os = "linux")]
fn ipc_command_until(command: &str, deadline: Instant) -> Result<Vec<u8>, String> {
    use std::io::{Read, Write};
    use std::os::unix::net::UnixStream;
    let deadline = deadline.min(Instant::now() + IPC_TIMEOUT);
    if Instant::now() >= deadline {
        return Err("Hyprland IPC deadline exceeded".to_owned());
    }
    let socket = ipc_socket()?;
    // Hyprland's endpoint is a local Unix socket. Connect is local-kernel
    // bounded; all potentially blocking I/O below uses the one total deadline.
    let mut stream = UnixStream::connect(&socket)
        .map_err(|error| format!("Hyprland IPC unavailable: {error}"))?;
    let remaining = deadline.saturating_duration_since(Instant::now());
    if remaining.is_zero() {
        return Err("Hyprland IPC deadline exceeded".to_owned());
    }
    stream
        .set_read_timeout(Some(remaining))
        .map_err(|e| e.to_string())?;
    stream
        .set_write_timeout(Some(remaining))
        .map_err(|e| e.to_string())?;
    stream
        .write_all(command.as_bytes())
        .map_err(|error| format!("Hyprland IPC write failed: {error}"))?;
    let mut output = Vec::new();
    let mut buffer = [0u8; 8192];
    loop {
        let remaining = deadline.saturating_duration_since(Instant::now());
        if remaining.is_zero() {
            return Err("Hyprland IPC deadline exceeded".to_owned());
        }
        stream
            .set_read_timeout(Some(remaining))
            .map_err(|e| e.to_string())?;
        match stream.read(&mut buffer) {
            Ok(0) => break,
            Ok(read) => {
                output.extend_from_slice(&buffer[..read]);
                if output.len() > MAX_IPC_BYTES {
                    return Err("Hyprland IPC response too large".to_owned());
                }
            }
            Err(error) => return Err(format!("Hyprland IPC read failed: {error}")),
        }
    }
    if output.len() > MAX_IPC_BYTES {
        return Err("Hyprland IPC response too large".to_owned());
    }
    let text = String::from_utf8_lossy(&output);
    if text.trim_start().starts_with("error") {
        return Err(text.trim().to_owned());
    }
    Ok(output)
}
