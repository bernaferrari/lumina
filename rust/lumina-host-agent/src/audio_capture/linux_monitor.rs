//! Speaker output only. PipeWire's PulseAudio compatibility server exposes
//! each sink's monitor. Never substitute the default input/microphone.
use lumina_encode::{AudioEncoder, EncodedAudioFrame};
use std::{
    io::{ErrorKind, Read},
    os::fd::AsRawFd,
    process::{Child, ChildStdout, Command, Stdio},
    sync::{
        Arc,
        atomic::{AtomicBool, AtomicUsize, Ordering},
    },
    thread,
    time::{Duration, Instant, SystemTime, UNIX_EPOCH},
};
use tokio::sync::broadcast;

const FRAME_BYTES: usize = 960 * 2 * 2;
const READ_LIMIT: Duration = Duration::from_secs(2);

struct Process(Child);
impl Drop for Process {
    fn drop(&mut self) {
        let _ = self.0.kill();
        let _ = self.0.wait();
    }
}
struct Monitor {
    _child: Process,
    output: ChildStdout,
}

fn monitor_name(sink: &str) -> anyhow::Result<String> {
    let sink = sink.trim();
    anyhow::ensure!(
        !sink.is_empty()
            && sink.len() <= 255
            && sink
                .bytes()
                .all(|c| c.is_ascii_alphanumeric() || b"_.:-".contains(&c)),
        "invalid default speaker sink"
    );
    Ok(format!("{sink}.monitor"))
}

fn default_monitor(enabled: &AtomicBool) -> anyhow::Result<String> {
    let child = Command::new("/usr/bin/pactl")
        .arg("get-default-sink")
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()?;
    let mut child = Process(child);
    let deadline = Instant::now() + READ_LIMIT;
    loop {
        if let Some(status) = child.0.try_wait()? {
            anyhow::ensure!(
                status.success(),
                "default speaker unavailable from PulseAudio/PipeWire"
            );
            let mut output = Vec::new();
            child
                .0
                .stdout
                .take()
                .ok_or_else(|| anyhow::anyhow!("missing sink response"))?
                .take(1024)
                .read_to_end(&mut output)?;
            return monitor_name(std::str::from_utf8(&output)?);
        }
        if !enabled.load(Ordering::Acquire) || Instant::now() >= deadline {
            anyhow::bail!("speaker lookup cancelled or timed out");
        }
        thread::sleep(Duration::from_millis(10));
    }
}

fn read_frame(
    reader: &mut (impl Read + AsRawFd),
    bytes: &mut [u8],
    enabled: &AtomicBool,
    limit: Duration,
) -> anyhow::Result<bool> {
    let deadline = Instant::now() + limit;
    let mut filled = 0;
    while filled < bytes.len() {
        if !enabled.load(Ordering::Acquire) {
            return Ok(false);
        }
        let remaining = deadline.saturating_duration_since(Instant::now());
        anyhow::ensure!(
            !remaining.is_zero(),
            "speaker monitor stopped producing audio"
        );
        let mut fd = libc::pollfd {
            fd: reader.as_raw_fd(),
            events: libc::POLLIN,
            revents: 0,
        };
        // SAFETY: one live owned descriptor, one valid pollfd, bounded wait.
        let ready = unsafe { libc::poll(&mut fd, 1, remaining.as_millis().clamp(1, 50) as i32) };
        if ready < 0 {
            let error = std::io::Error::last_os_error();
            if error.kind() == ErrorKind::Interrupted {
                continue;
            }
            return Err(error.into());
        }
        if ready == 0 {
            continue;
        }
        match reader.read(&mut bytes[filled..]) {
            Ok(0) => anyhow::bail!("speaker monitor disconnected"),
            Ok(count) => filled += count,
            Err(error) if error.kind() == ErrorKind::Interrupted => {}
            Err(error) => return Err(error.into()),
        }
    }
    Ok(true)
}

pub(super) fn run(
    sender: &broadcast::Sender<EncodedAudioFrame>,
    enabled: &Arc<AtomicBool>,
    video: &Arc<AtomicUsize>,
) -> anyhow::Result<()> {
    let device = default_monitor(enabled)?;
    let mut child = Command::new("/usr/bin/parec")
        .args([
            "--raw",
            "--format=s16le",
            "--rate=48000",
            "--channels=2",
            "--latency-msec=20",
        ])
        .arg(format!("--device={device}"))
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()?;
    let output = child
        .stdout
        .take()
        .ok_or_else(|| anyhow::anyhow!("speaker monitor output missing"))?;
    let mut monitor = Monitor {
        _child: Process(child),
        output,
    };
    let mut encoder = AudioEncoder::new(48_000, 2)?;
    let mut bytes = [0u8; FRAME_BYTES];
    let mut samples = [0i16; FRAME_BYTES / 2];
    let mut proven = false;
    while sender.receiver_count() > 0
        && video.load(Ordering::Acquire) > 0
        && read_frame(&mut monitor.output, &mut bytes, enabled, READ_LIMIT)?
    {
        for (sample, pair) in samples.iter_mut().zip(bytes.as_chunks::<2>().0.iter()) {
            *sample = i16::from_le_bytes(*pair);
        }
        let timestamp_us = SystemTime::now()
            .duration_since(UNIX_EPOCH)?
            .as_micros()
            .min(u64::MAX as u128) as u64;
        let frame = encoder.encode(&samples, timestamp_us.saturating_sub(20_000))?;
        if !proven {
            tracing::info!("system speaker monitor audio ready (48000 Hz, stereo)");
            proven = true;
        }
        let _ = sender.send(frame);
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{io::Write, os::unix::net::UnixStream};
    #[test]
    fn source_is_always_a_speaker_monitor() {
        assert_eq!(
            monitor_name("alsa_output.pci-00.stereo\n").unwrap(),
            "alsa_output.pci-00.stereo.monitor"
        );
        for name in ["", "sink\ninput", "--device=mic", "sink; cat", "a b"] {
            assert!(monitor_name(name).is_err());
        }
    }
    #[test]
    fn fragmented_pcm_frame_is_reassembled_without_dropping_samples() {
        let (mut reader, mut writer) = UnixStream::pair().unwrap();
        let source = [1u8, 2, 3, 4, 5, 6];
        let worker = thread::spawn(move || {
            writer.write_all(&source[..1]).unwrap();
            writer.write_all(&source[1..]).unwrap();
        });
        let mut bytes = [0u8; 6];
        assert!(read_frame(&mut reader, &mut bytes, &AtomicBool::new(true), READ_LIMIT).unwrap());
        assert_eq!(bytes, source);
        worker.join().unwrap();
    }
    #[test]
    fn dead_monitor_and_cancellation_are_bounded() {
        let (mut reader, _writer) = UnixStream::pair().unwrap();
        let mut bytes = [0u8; 4];
        let started = Instant::now();
        assert!(
            read_frame(
                &mut reader,
                &mut bytes,
                &AtomicBool::new(true),
                Duration::from_millis(20)
            )
            .is_err()
        );
        assert!(started.elapsed() < Duration::from_millis(200));
        assert!(!read_frame(&mut reader, &mut bytes, &AtomicBool::new(false), READ_LIMIT).unwrap());
    }
}
