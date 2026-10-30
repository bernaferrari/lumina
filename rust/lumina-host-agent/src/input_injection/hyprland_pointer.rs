//! Bounded compositor delivery of global logical pointer coordinates.
#![cfg_attr(not(target_os = "linux"), allow(dead_code))]
use std::io::{self, ErrorKind, Read, Write};
use std::os::unix::net::UnixStream;
use std::path::PathBuf;
use std::time::{Duration, Instant};

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum PointerDialect {
    Legacy,
    Lua,
}

pub(super) struct HyprlandPointer {
    socket: PathBuf,
    dialect: PointerDialect,
}
impl HyprlandPointer {
    pub(super) fn new(socket: PathBuf) -> io::Result<Self> {
        let version: serde_json::Value =
            serde_json::from_slice(&request(&socket, "j/version", 16_384)?).map_err(|_| {
                io::Error::new(ErrorKind::InvalidData, "invalid compositor version")
            })?;
        let dialect = pointer_dialect(&version).ok_or_else(|| {
            io::Error::new(
                ErrorKind::InvalidData,
                "unrecognized compositor version; cannot position pointer safely",
            )
        })?;
        Ok(Self { socket, dialect })
    }
    pub(super) fn move_global(&self, x: i32, y: i32) -> io::Result<()> {
        move_hyprland_cursor(&self.socket, x, y, self.dialect)
    }
    /// Wire virtual keys use the US physical key convention. Configure only our
    /// generated keyboard, never the person's real keyboards or global layout.
    pub(super) fn configure_remote_keyboard(&self, name: &str) -> io::Result<()> {
        for command in remote_keyboard_commands(name, self.dialect)? {
            let response = request(&self.socket, &command, 64)?;
            if response != b"ok" && response != b"ok\n" {
                return Err(io::Error::other(
                    "compositor rejected remote keyboard layout",
                ));
            }
        }
        Ok(())
    }
}

fn pointer_dialect(version: &serde_json::Value) -> Option<PointerDialect> {
    let version = version
        .get("version")
        .or_else(|| version.get("tag"))?
        .as_str()?
        .trim_start_matches('v');
    let mut parts = version.split('.');
    let major: u32 = parts.next()?.parse().ok()?;
    let minor: u32 = parts.next()?.parse().ok()?;
    Some(if major > 0 || minor >= 55 {
        PointerDialect::Lua
    } else {
        PointerDialect::Legacy
    })
}

fn remote_keyboard_commands(name: &str, dialect: PointerDialect) -> io::Result<Vec<String>> {
    // Validate once before constructing any IPC, including legacy per-option requests.
    let command = remote_keyboard_command(name, dialect)?;
    if dialect == PointerDialect::Lua {
        return Ok(vec![command]);
    }
    Ok([
        ("kb_layout", "us"),
        ("kb_variant", ""),
        ("kb_options", ""),
        ("kb_model", "pc105"),
        ("kb_rules", ""),
    ]
    .into_iter()
    .map(|(key, value)| format!("keyword device:{name}:{key} {value}"))
    .collect())
}

fn remote_keyboard_command(name: &str, dialect: PointerDialect) -> io::Result<String> {
    let generated = name
        .strip_prefix("lumina-remote-input-p")
        .and_then(|tail| tail.split_once("-n"));
    if name.len() > 96
        || !generated.is_some_and(|(pid, serial)| {
            !pid.is_empty()
                && !serial.is_empty()
                && pid.bytes().all(|b| b.is_ascii_digit())
                && serial.bytes().all(|b| b.is_ascii_digit())
        })
    {
        return Err(io::Error::new(
            ErrorKind::InvalidInput,
            "not a generated Lumina keyboard name",
        ));
    }
    Ok(match dialect {
        PointerDialect::Legacy => format!("keyword device:{name}:kb_layout us"),
        PointerDialect::Lua => format!(
            r#"eval hl.device({{ name = "{name}", kb_layout = "us", kb_variant = "", kb_options = "", kb_model = "pc105", kb_rules = "" }})"#
        ),
    })
}

pub(super) fn hyprland_socket() -> Option<PathBuf> {
    let runtime = std::env::var_os("XDG_RUNTIME_DIR")?;
    let instance = std::env::var_os("HYPRLAND_INSTANCE_SIGNATURE").filter(|s| !s.is_empty())?;
    Some(
        PathBuf::from(runtime)
            .join("hypr")
            .join(instance)
            .join(".socket.sock"),
    )
}

fn move_hyprland_cursor(
    socket: &std::path::Path,
    x: i32,
    y: i32,
    dialect: PointerDialect,
) -> io::Result<()> {
    // Hyprland 0.55+ evaluates dispatch arguments as Lua. Only integer
    // coordinates enter this fixed expression; no peer-provided code is used.
    let command = match dialect {
        PointerDialect::Legacy => format!("dispatch movecursor {x} {y}"),
        PointerDialect::Lua => {
            format!("eval hl.dispatch(hl.dsp.cursor.move({{ x = {x}, y = {y} }}))")
        }
    };
    let response = request(socket, &command, 64)?;
    if response == b"ok" || response == b"ok\n" {
        Ok(())
    } else {
        Err(io::Error::other("compositor rejected pointer position"))
    }
}

fn request(socket: &std::path::Path, command: &str, limit: usize) -> io::Result<Vec<u8>> {
    let deadline = Instant::now() + Duration::from_millis(150);
    let address = socket2::SockAddr::unix(socket)?;
    let connection = socket2::Socket::new(socket2::Domain::UNIX, socket2::Type::STREAM, None)?;
    connection.connect_timeout(&address, Duration::from_millis(150))?;
    let mut stream = UnixStream::from(connection);
    let remaining = deadline.saturating_duration_since(Instant::now());
    if remaining.is_zero() {
        return Err(io::Error::new(
            ErrorKind::TimedOut,
            "compositor pointer connect timed out",
        ));
    }
    stream.set_write_timeout(Some(remaining))?;
    stream.write_all(command.as_bytes())?;
    stream.set_nonblocking(true)?;
    let mut response = Vec::new();
    loop {
        let remaining = deadline.saturating_duration_since(Instant::now());
        if remaining.is_zero() {
            return Err(io::Error::new(
                ErrorKind::TimedOut,
                "compositor pointer delivery timed out",
            ));
        }
        let mut chunk = [0; 1024];
        let count = match stream.read(&mut chunk) {
            Ok(count) => count,
            Err(error) if error.kind() == ErrorKind::WouldBlock => {
                use rustix::event::{PollFd, PollFlags, Timespec, poll};
                let timeout = Timespec::try_from(remaining).map_err(|_| {
                    io::Error::new(
                        ErrorKind::InvalidInput,
                        "invalid compositor pointer deadline",
                    )
                })?;
                let mut descriptors = [PollFd::new(&stream, PollFlags::IN)];
                match poll(&mut descriptors, Some(&timeout)) {
                    Ok(_) => continue,
                    Err(error) if error == rustix::io::Errno::INTR => continue,
                    Err(error) => return Err(error.into()),
                }
            }
            Err(error) if error.kind() == ErrorKind::Interrupted => continue,
            Err(error) => return Err(error),
        };
        if count == 0 {
            break;
        }
        response.extend_from_slice(&chunk[..count]);
        if response.len() > limit {
            return Err(io::Error::new(
                ErrorKind::InvalidData,
                "invalid compositor pointer response",
            ));
        }
        if response == b"ok" || response == b"ok\n" {
            return Ok(response);
        }
    }
    Ok(response)
}

#[cfg(test)]
mod tests {
    static COUNTER: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(1);
    #[test]
    fn remote_keyboard_layout_targets_only_generated_device_names() {
        let name = "lumina-remote-input-p1620-n2";
        assert_eq!(
            super::remote_keyboard_command(name, super::PointerDialect::Legacy).unwrap(),
            "keyword device:lumina-remote-input-p1620-n2:kb_layout us"
        );
        for invalid in [
            "",
            "physical-keyboard",
            "lumina-remote-input-p1-n",
            "lumina-remote-input-p1-n2\"; os.execute('bad')",
        ] {
            assert!(super::remote_keyboard_command(invalid, super::PointerDialect::Lua).is_err());
        }
    }

    #[test]
    fn legacy_keyboard_clears_inherited_layout_settings() {
        let commands = super::remote_keyboard_commands(
            "lumina-remote-input-p1620-n2",
            super::PointerDialect::Legacy,
        )
        .unwrap();
        assert_eq!(
            commands,
            [
                "kb_layout us",
                "kb_variant ",
                "kb_options ",
                "kb_model pc105",
                "kb_rules "
            ]
            .map(|option| format!("keyword device:lumina-remote-input-p1620-n2:{option}"))
        );
    }

    #[test]
    fn legacy_keyboard_setup_delivers_every_device_option_to_compositor() {
        use std::os::unix::net::UnixListener;
        let directory = std::env::temp_dir().join(format!(
            "lumina-keyboard-options-{}-{}",
            std::process::id(),
            COUNTER.fetch_add(1, std::sync::atomic::Ordering::Relaxed)
        ));
        std::fs::create_dir(&directory).unwrap();
        let path = directory.join("ipc.sock");
        let listener = UnixListener::bind(&path).unwrap();
        listener.set_nonblocking(true).unwrap();
        let host = std::thread::spawn(move || {
            let deadline = std::time::Instant::now() + std::time::Duration::from_millis(500);
            let mut commands = Vec::new();
            while std::time::Instant::now() < deadline && commands.len() < 5 {
                let (mut client, _) = match listener.accept() {
                    Ok(connection) => connection,
                    Err(error) if error.kind() == std::io::ErrorKind::WouldBlock => {
                        std::thread::sleep(std::time::Duration::from_millis(1));
                        continue;
                    }
                    Err(error) => panic!("{error}"),
                };
                client
                    .set_read_timeout(Some(std::time::Duration::from_millis(200)))
                    .unwrap();
                let mut bytes = [0; 256];
                let count = std::io::Read::read(&mut client, &mut bytes).unwrap();
                commands.push(String::from_utf8(bytes[..count].to_vec()).unwrap());
                std::io::Write::write_all(&mut client, b"ok").unwrap();
            }
            commands
        });
        let compositor = super::HyprlandPointer {
            socket: path.clone(),
            dialect: super::PointerDialect::Legacy,
        };
        compositor
            .configure_remote_keyboard("lumina-remote-input-p1620-n2")
            .unwrap();
        let commands = host.join().unwrap();
        assert_eq!(
            commands.len(),
            5,
            "legacy keyboard must clear inherited keymap configuration"
        );
        assert!(
            commands
                .contains(&"keyword device:lumina-remote-input-p1620-n2:kb_variant ".to_string())
        );
        assert!(
            commands
                .contains(&"keyword device:lumina-remote-input-p1620-n2:kb_options ".to_string())
        );
        assert!(
            commands.contains(
                &"keyword device:lumina-remote-input-p1620-n2:kb_model pc105".to_string()
            )
        );
        assert!(
            commands.contains(&"keyword device:lumina-remote-input-p1620-n2:kb_rules ".to_string())
        );
        std::fs::remove_file(path).unwrap();
        std::fs::remove_dir(directory).unwrap();
    }

    #[test]
    fn lua_remote_keyboard_setup_is_bounded_and_device_specific() {
        use std::os::unix::net::UnixListener;
        let path = std::path::PathBuf::from("/tmp").join(format!(
            "lumina-keyboard-{}-{}.sock",
            std::process::id(),
            COUNTER.fetch_add(1, std::sync::atomic::Ordering::Relaxed)
        ));
        let listener = UnixListener::bind(&path).unwrap();
        let host = std::thread::spawn(move || {
            let (mut client, _) = listener.accept().unwrap();
            let mut request = [0; 512];
            let count = std::io::Read::read(&mut client, &mut request).unwrap();
            assert_eq!(
                &request[..count],
                br#"eval hl.device({ name = "lumina-remote-input-p1620-n2", kb_layout = "us", kb_variant = "", kb_options = "", kb_model = "pc105", kb_rules = "" })"#
            );
            std::io::Write::write_all(&mut client, b"ok").unwrap();
        });
        let compositor = super::HyprlandPointer {
            socket: path.clone(),
            dialect: super::PointerDialect::Lua,
        };
        compositor
            .configure_remote_keyboard("lumina-remote-input-p1620-n2")
            .unwrap();
        host.join().unwrap();
        std::fs::remove_file(path).unwrap();
    }

    #[test]
    fn selected_output_pointer_uses_global_coordinates_without_absolute_normalization() {
        use std::os::unix::net::UnixListener;
        let path = std::path::PathBuf::from("/tmp").join(format!(
            "lumina-pointer-{}-{}.sock",
            std::process::id(),
            COUNTER.fetch_add(1, std::sync::atomic::Ordering::Relaxed)
        ));
        let listener = UnixListener::bind(&path).unwrap();
        let host = std::thread::spawn(move || {
            let (mut client, _) = listener.accept().unwrap();
            client
                .set_read_timeout(Some(std::time::Duration::from_secs(1)))
                .unwrap();
            let mut request = [0; 128];
            let count = std::io::Read::read(&mut client, &mut request).unwrap();
            assert_eq!(&request[..count], b"dispatch movecursor -960 580");
            std::io::Write::write_all(&mut client, b"ok").unwrap();
        });
        super::move_hyprland_cursor(&path, -960, 580, super::PointerDialect::Legacy).unwrap();
        host.join().unwrap();
        std::fs::remove_file(path).unwrap();
    }

    #[test]
    fn compositor_rejection_does_not_allow_an_unpositioned_click() {
        use std::os::unix::net::UnixListener;
        let path = std::path::PathBuf::from("/tmp").join(format!(
            "lumina-pointer-reject-{}-{}.sock",
            std::process::id(),
            COUNTER.fetch_add(1, std::sync::atomic::Ordering::Relaxed)
        ));
        let listener = UnixListener::bind(&path).unwrap();
        let host = std::thread::spawn(move || {
            let (mut client, _) = listener.accept().unwrap();
            let mut request = [0; 128];
            std::io::Read::read(&mut client, &mut request).unwrap();
            std::io::Write::write_all(&mut client, b"error: no output").unwrap();
        });
        assert!(
            super::move_hyprland_cursor(&path, -960, 580, super::PointerDialect::Legacy).is_err()
        );
        host.join().unwrap();
        std::fs::remove_file(path).unwrap();
    }
    #[test]
    fn stalled_compositor_has_one_short_delivery_deadline() {
        use std::os::unix::net::UnixListener;
        let path = std::path::PathBuf::from("/tmp").join(format!(
            "lumina-pointer-wait-{}-{}.sock",
            std::process::id(),
            COUNTER.fetch_add(1, std::sync::atomic::Ordering::Relaxed)
        ));
        let listener = UnixListener::bind(&path).unwrap();
        let (release, wait) = std::sync::mpsc::channel();
        let host = std::thread::spawn(move || {
            let (mut client, _) = listener.accept().unwrap();
            let mut request = [0; 128];
            std::io::Read::read(&mut client, &mut request).unwrap();
            let _ = wait.recv_timeout(std::time::Duration::from_secs(1));
        });
        let start = std::time::Instant::now();
        assert!(
            super::move_hyprland_cursor(&path, 960, 580, super::PointerDialect::Legacy).is_err()
        );
        assert!(start.elapsed() < std::time::Duration::from_millis(500));
        release.send(()).unwrap();
        host.join().unwrap();
        std::fs::remove_file(path).unwrap();
    }
    #[test]
    fn lua_compositor_is_probed_once_then_receives_typed_coordinate_dispatches() {
        use std::os::unix::net::UnixListener;
        let path = std::path::PathBuf::from("/tmp").join(format!(
            "lumina-pointer-lua-{}-{}.sock",
            std::process::id(),
            COUNTER.fetch_add(1, std::sync::atomic::Ordering::Relaxed)
        ));
        let listener = UnixListener::bind(&path).unwrap();
        let host = std::thread::spawn(move || {
            for (expected, response) in [
                ("j/version", "{\"version\":\"0.56.2\"}"),
                (
                    "eval hl.dispatch(hl.dsp.cursor.move({ x = -960, y = 580 }))",
                    "ok",
                ),
                (
                    "eval hl.dispatch(hl.dsp.cursor.move({ x = 1920, y = 12 }))",
                    "ok",
                ),
            ] {
                let (mut client, _) = listener.accept().unwrap();
                client
                    .set_read_timeout(Some(std::time::Duration::from_secs(1)))
                    .unwrap();
                let mut request = [0; 256];
                let count = std::io::Read::read(&mut client, &mut request).unwrap();
                assert_eq!(&request[..count], expected.as_bytes());
                std::io::Write::write_all(&mut client, response.as_bytes()).unwrap();
            }
        });
        let pointer = super::HyprlandPointer::new(path.clone()).unwrap();
        pointer.move_global(-960, 580).unwrap();
        pointer.move_global(1920, 12).unwrap();
        host.join().unwrap();
        std::fs::remove_file(path).unwrap();
    }

    #[test]
    fn dialect_matches_the_compositor_dispatch_migration_and_rejects_unknown_versions() {
        use super::{PointerDialect, pointer_dialect};
        assert_eq!(
            pointer_dialect(&serde_json::json!({"version":"0.54.3"})),
            Some(PointerDialect::Legacy)
        );
        assert_eq!(
            pointer_dialect(&serde_json::json!({"tag":"v0.55.0"})),
            Some(PointerDialect::Lua)
        );
        assert_eq!(
            pointer_dialect(&serde_json::json!({"version":"0.56.2"})),
            Some(PointerDialect::Lua)
        );
        assert_eq!(
            pointer_dialect(&serde_json::json!({"version":"unknown"})),
            None
        );
    }
}
