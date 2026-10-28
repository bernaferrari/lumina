//! Bounded, session-owned Wayland text helper processes.
//! No native input is emitted here; fixtures exercise the same process lifecycle.
use std::{
    io::{self, ErrorKind, Read, Write},
    path::Path,
    process::{Child, Command, ExitStatus, Stdio},
    sync::atomic::{AtomicU64, Ordering},
    time::{Duration, Instant},
};
const TEXT_PROCESS_TIMEOUT: Duration = Duration::from_secs(2);
static OWNER_SERIAL: AtomicU64 = AtomicU64::new(1);

fn helper_error(error: io::Error) -> io::Error {
    // A clipboard/helper failure says nothing about the health of uinput.
    io::Error::new(
        ErrorKind::Unsupported,
        format!("Wayland text helper unavailable: {error}"),
    )
}

struct OwnedChild(Child);
impl Drop for OwnedChild {
    fn drop(&mut self) {
        let _ = self.0.kill();
        let _ = self.0.wait();
    }
}

pub(super) fn run_wtype(text: &str) -> io::Result<()> {
    let mut child = OwnedChild(
        Command::new("wtype")
            .arg("--")
            .arg(text)
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn()
            .map_err(helper_error)?,
    );
    wait_for_child(&mut child.0, Instant::now() + TEXT_PROCESS_TIMEOUT).map_err(helper_error)
}

pub(super) struct WaylandClipboard {
    owner: OwnedChild,
    deadline: Instant,
}

impl WaylandClipboard {
    pub(super) fn new(text: &str) -> io::Result<Self> {
        Self::with_commands(
            text,
            Path::new("wl-copy"),
            Path::new("wl-paste"),
            TEXT_PROCESS_TIMEOUT,
        )
        .map_err(helper_error)
    }

    fn with_commands(text: &str, copy: &Path, paste: &Path, timeout: Duration) -> io::Result<Self> {
        let deadline = Instant::now() + timeout;
        // wl-copy also advertises standard text MIME aliases. A unique extra
        // text type lets us observe ownership without reading (and consuming)
        // a paste-once offer or mistaking the previous selection for readiness.
        let marker = format!(
            "text/plain;charset=utf-8;lumina-owner=p{}-n{}",
            std::process::id(),
            OWNER_SERIAL.fetch_add(1, Ordering::Relaxed)
        );
        let mut owner = OwnedChild(
            Command::new(copy)
                .args([
                    "--foreground",
                    "--paste-once",
                    "--primary",
                    "--type",
                    &marker,
                ])
                .stdin(Stdio::piped())
                .stdout(Stdio::null())
                .stderr(Stdio::null())
                .spawn()?,
        );
        let mut stdin =
            owner.0.stdin.take().ok_or_else(|| {
                io::Error::new(ErrorKind::BrokenPipe, "wl-copy stdin unavailable")
            })?;
        let payload = text.as_bytes().to_vec();
        let (sent, written) = std::sync::mpsc::sync_channel(1);
        std::thread::spawn(move || {
            let result = stdin.write_all(&payload);
            drop(stdin);
            let _ = sent.send(result);
        });
        written
            .recv_timeout(deadline.saturating_duration_since(Instant::now()))
            .map_err(|_| {
                io::Error::new(
                    ErrorKind::TimedOut,
                    "wl-copy did not read text before its deadline",
                )
            })??;
        let mut clipboard = Self { owner, deadline };
        clipboard.wait_ready(paste, &marker)?;
        Ok(clipboard)
    }

    fn wait_ready(&mut self, paste: &Path, marker: &str) -> io::Result<()> {
        loop {
            if self.owner.0.try_wait()?.is_some() {
                return Err(io::Error::new(
                    ErrorKind::BrokenPipe,
                    "wl-copy exited before clipboard ownership was ready",
                ));
            }
            if Instant::now() >= self.deadline {
                return Err(io::Error::new(
                    ErrorKind::TimedOut,
                    "Wayland clipboard ownership was not ready",
                ));
            }
            let mut probe = OwnedChild(
                Command::new(paste)
                    .args(["--primary", "--list-types"])
                    .stdin(Stdio::null())
                    .stdout(Stdio::piped())
                    .stderr(Stdio::null())
                    .spawn()?,
            );
            let status = wait_for_exit(&mut probe.0, self.deadline)?;
            let mut types = String::new();
            if let Some(stdout) = probe.0.stdout.take() {
                stdout.take(16 * 1024).read_to_string(&mut types)?;
            }
            if status.success() && types.lines().any(|line| line == marker) {
                // Do not acknowledge an owner that exited while the probe ran.
                if self.owner.0.try_wait()?.is_none() {
                    return Ok(());
                }
            }
            std::thread::sleep(Duration::from_millis(10));
        }
    }

    /// Wait for the foreground offer to finish after submitting Shift+Insert.
    /// wl-copy exits for either a served paste or selection cancellation; this
    /// acknowledges helper completion, never claims target application delivery.
    pub(super) fn finish_paste(&mut self) -> io::Result<()> {
        wait_for_child(&mut self.owner.0, self.deadline).map_err(helper_error)
    }
}

fn wait_for_exit(child: &mut Child, deadline: Instant) -> io::Result<ExitStatus> {
    loop {
        if let Some(status) = child.try_wait()? {
            return Ok(status);
        }
        if Instant::now() >= deadline {
            return Err(io::Error::new(
                ErrorKind::TimedOut,
                "text input helper exceeded its deadline",
            ));
        }
        std::thread::sleep(Duration::from_millis(10));
    }
}
fn wait_for_child(child: &mut Child, deadline: Instant) -> io::Result<()> {
    let status = wait_for_exit(child, deadline)?;
    if status.success() {
        Ok(())
    } else {
        Err(io::Error::other(format!(
            "text input helper exited with {status}"
        )))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::PermissionsExt;
    struct Fixture {
        directory: std::path::PathBuf,
    }
    impl Fixture {
        fn new() -> Self {
            let directory = std::env::temp_dir().join(format!(
                "lumina-clipboard-fixture-{}-{}",
                std::process::id(),
                OWNER_SERIAL.fetch_add(1, Ordering::Relaxed)
            ));
            std::fs::create_dir(&directory).unwrap();
            let copy = directory.join("copy");
            std::fs::write(
                &copy,
                r#"#!/bin/sh
cd "$(dirname "$0")" || exit 1
foreground=false
primary=false
for arg do
  if [ "$previous" = --type ]; then marker=$arg; fi
  [ "$arg" = --foreground ] && foreground=true
  [ "$arg" = --primary ] && primary=true
  previous=$arg
done
[ "$foreground" = true ] && [ "$primary" = true ] || exit 31
cat > payload
printf '%s\n' "$marker" > offered
printf '%s\n' "$$" > pid
while [ ! -f finish ]; do :; done
exit 0
"#,
            )
            .unwrap();
            let paste = directory.join("paste");
            std::fs::write(
                &paste,
                r#"#!/bin/sh
cd "$(dirname "$0")" || exit 1
[ "$1" = --primary ] && [ "$2" = --list-types ] || exit 32
if [ -f ready ]; then cat offered; else printf 'text/plain\n'; fi
"#,
            )
            .unwrap();
            for path in [&copy, &paste] {
                std::fs::set_permissions(path, std::fs::Permissions::from_mode(0o700)).unwrap();
            }
            Self { directory }
        }
        fn allow_ready(&self) {
            std::fs::write(self.directory.join("ready"), "").unwrap();
        }
        fn start(&self, timeout: Duration) -> io::Result<WaylandClipboard> {
            WaylandClipboard::with_commands(
                "Olá 🌍\n",
                &self.directory.join("copy"),
                &self.directory.join("paste"),
                timeout,
            )
        }
    }
    impl Drop for Fixture {
        fn drop(&mut self) {
            let _ = std::fs::remove_dir_all(&self.directory);
        }
    }
    fn wait_file(path: &Path) {
        let deadline = Instant::now() + Duration::from_secs(1);
        while !path.exists() {
            assert!(Instant::now() < deadline, "fixture helper did not start");
            std::thread::sleep(Duration::from_millis(1));
        }
    }
    #[test]
    fn foreground_offer_is_ready_before_caller_can_paste_and_waits_for_completion() {
        let fixture = Fixture::new();
        let directory = fixture.directory.clone();
        let (sent, received) = std::sync::mpsc::channel();
        let worker = std::thread::spawn(move || {
            let clipboard = WaylandClipboard::with_commands(
                "Olá 🌍\n",
                &directory.join("copy"),
                &directory.join("paste"),
                Duration::from_secs(1),
            );
            sent.send(clipboard).unwrap();
        });
        wait_file(&fixture.directory.join("pid"));
        assert!(
            received.try_recv().is_err(),
            "previous text/plain offer must not count as ownership readiness"
        );
        fixture.allow_ready();
        let mut clipboard = received
            .recv_timeout(Duration::from_secs(1))
            .unwrap()
            .unwrap();
        assert!(
            clipboard.owner.0.try_wait().unwrap().is_none(),
            "foreground owner remains alive until offer completion"
        );
        assert_eq!(
            std::fs::read_to_string(fixture.directory.join("payload")).unwrap(),
            "Olá 🌍\n"
        );
        std::fs::write(fixture.directory.join("finish"), "").unwrap();
        clipboard.finish_paste().unwrap();
        worker.join().unwrap();
    }
    #[test]
    fn dropping_offer_kills_and_reaps_the_actual_foreground_owner() {
        let fixture = Fixture::new();
        fixture.allow_ready();
        let clipboard = fixture.start(Duration::from_secs(1)).unwrap();
        let pid = clipboard.owner.0.id();
        drop(clipboard);
        let status = Command::new("sh")
            .args(["-c", &format!("kill -0 {pid} 2>/dev/null")])
            .status()
            .unwrap();
        assert!(!status.success());
    }
    #[test]
    fn unconsumed_offer_timeout_is_local_to_text_operation_and_is_cleaned_up() {
        let fixture = Fixture::new();
        fixture.allow_ready();
        let mut clipboard = fixture.start(Duration::from_secs(2)).unwrap();
        clipboard.deadline = Instant::now() + Duration::from_millis(20);
        assert_eq!(
            clipboard.finish_paste().unwrap_err().kind(),
            ErrorKind::Unsupported
        );
        let pid = clipboard.owner.0.id();
        drop(clipboard);
        assert!(!Command::new("sh")
            .args(["-c", &format!("kill -0 {pid} 2>/dev/null")])
            .status()
            .unwrap()
            .success());
    }
    #[test]
    fn readiness_probe_never_reads_the_one_shot_payload() {
        let fixture = Fixture::new();
        fixture.allow_ready();
        let mut clipboard = fixture.start(Duration::from_secs(1)).unwrap();
        assert!(clipboard.owner.0.try_wait().unwrap().is_none());
    }
}
