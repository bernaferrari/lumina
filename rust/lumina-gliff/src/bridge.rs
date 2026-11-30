//! Bounded full-duplex bridge from libssh2's nonblocking channel to Tokio I/O.
use std::io::{self, Read, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::{
    Arc,
    atomic::{AtomicBool, Ordering},
};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

const BUFFER_LIMIT: usize = 256 * 1024;

pub struct Bridge {
    stop: Arc<AtomicBool>,
    worker: Option<JoinHandle<()>>,
}

impl Bridge {
    pub fn open(mut channel: crate::ssh::Channel) -> io::Result<(TcpStream, Self)> {
        channel.set_nonblocking();
        let listener = TcpListener::bind(("127.0.0.1", 0))?;
        let client = TcpStream::connect(listener.local_addr()?)?;
        // Only the socket we just opened may receive the authenticated stream.
        // Another local process could otherwise race the accept.
        let expected_peer = client.local_addr()?;
        let socket = loop {
            let (socket, peer) = listener.accept()?;
            if peer == expected_peer {
                break socket;
            }
        };
        socket.set_nonblocking(true)?;
        client.set_nonblocking(true)?;
        let stop = Arc::new(AtomicBool::new(false));
        let signal = Arc::clone(&stop);
        let worker = thread::Builder::new()
            .name("gliff-ssh".into())
            .spawn(move || {
                let _ = pump(&mut channel, socket, &signal);
            })?;
        Ok((
            client,
            Self {
                stop,
                worker: Some(worker),
            },
        ))
    }
}

impl Drop for Bridge {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Release);
        if let Some(worker) = self.worker.take() {
            let _ = worker.join();
        }
    }
}

fn read_some(reader: &mut impl Read, buffer: &mut Vec<u8>) -> io::Result<bool> {
    if buffer.len() >= BUFFER_LIMIT {
        return Ok(true);
    }
    let mut bytes = [0u8; 16384];
    let limit = (BUFFER_LIMIT - buffer.len()).min(bytes.len());
    match reader.read(&mut bytes[..limit]) {
        Ok(0) => Ok(false),
        Ok(n) => {
            buffer.extend_from_slice(&bytes[..n]);
            Ok(true)
        }
        Err(e)
            if e.kind() == io::ErrorKind::WouldBlock || e.kind() == io::ErrorKind::Interrupted =>
        {
            Ok(true)
        }
        Err(e) => Err(e),
    }
}
fn write_some(writer: &mut impl Write, buffer: &mut Vec<u8>) -> io::Result<()> {
    if buffer.is_empty() {
        return Ok(());
    }
    match writer.write(buffer) {
        Ok(0) => Err(io::ErrorKind::WriteZero.into()),
        Ok(n) => {
            buffer.drain(..n);
            Ok(())
        }
        Err(e)
            if e.kind() == io::ErrorKind::WouldBlock || e.kind() == io::ErrorKind::Interrupted =>
        {
            Ok(())
        }
        Err(e) => Err(e),
    }
}
fn pump(channel: &mut (impl Read + Write), socket: TcpStream, stop: &AtomicBool) -> io::Result<()> {
    pump_with_drain_timeout(channel, socket, stop, Duration::from_secs(2))
}

fn pump_with_drain_timeout(
    channel: &mut (impl Read + Write),
    mut socket: TcpStream,
    stop: &AtomicBool,
    drain_timeout: Duration,
) -> io::Result<()> {
    let mut to_remote = Vec::new();
    let mut to_client = Vec::new();
    let mut closing = false;
    let mut closing_since: Option<Instant> = None;
    while !stop.load(Ordering::Acquire) {
        if !closing {
            let client_open = read_some(&mut socket, &mut to_remote)?;
            let remote_open = read_some(channel, &mut to_client)?;
            closing = !client_open || !remote_open;
            if closing {
                closing_since = Some(Instant::now());
            }
        }
        write_some(channel, &mut to_remote)?;
        write_some(&mut socket, &mut to_client)?;
        if closing && to_remote.is_empty() && to_client.is_empty() {
            break;
        }
        if closing_since.is_some_and(|at| at.elapsed() >= drain_timeout) {
            break;
        }
        thread::sleep(Duration::from_millis(1));
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn pair() -> (TcpStream, TcpStream) {
        let listener = TcpListener::bind(("127.0.0.1", 0)).unwrap();
        let client = TcpStream::connect(listener.local_addr().unwrap()).unwrap();
        let (server, _) = listener.accept().unwrap();
        (client, server)
    }

    #[test]
    fn forwards_both_directions_and_stops() {
        let (mut client, local) = pair();
        let (mut remote, mut channel) = pair();
        local.set_nonblocking(true).unwrap();
        channel.set_nonblocking(true).unwrap();
        client
            .set_read_timeout(Some(Duration::from_secs(2)))
            .unwrap();
        remote
            .set_read_timeout(Some(Duration::from_secs(2)))
            .unwrap();
        let stop = Arc::new(AtomicBool::new(false));
        let signal = Arc::clone(&stop);
        let thread = thread::spawn(move || pump(&mut channel, local, &signal).unwrap());
        client.write_all(b"input").unwrap();
        remote.write_all(b"video").unwrap();
        let mut input = [0; 5];
        let mut video = [0; 5];
        remote.read_exact(&mut input).unwrap();
        client.read_exact(&mut video).unwrap();
        assert_eq!(&input, b"input");
        assert_eq!(&video, b"video");
        stop.store(true, Ordering::Release);
        thread.join().unwrap();
    }

    #[test]
    fn flushes_pending_data_before_closing() {
        let (mut client, local) = pair();
        let (mut remote, mut channel) = pair();
        local.set_nonblocking(true).unwrap();
        channel.set_nonblocking(true).unwrap();
        remote
            .set_read_timeout(Some(Duration::from_secs(2)))
            .unwrap();
        let stop = Arc::new(AtomicBool::new(false));
        let signal = Arc::clone(&stop);
        let worker = thread::spawn(move || pump(&mut channel, local, &signal).unwrap());
        let expected = vec![42; 64 * 1024];
        client.write_all(&expected).unwrap();
        client.shutdown(std::net::Shutdown::Write).unwrap();
        let mut actual = vec![0; expected.len()];
        remote.read_exact(&mut actual).unwrap();
        assert_eq!(actual, expected);
        worker.join().unwrap();
    }

    struct ScriptedIo {
        reads: Vec<io::Result<Vec<u8>>>,
        writes: Vec<io::Result<usize>>,
        written: Vec<u8>,
    }

    impl Read for ScriptedIo {
        fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
            if self.reads.is_empty() {
                return Ok(0);
            }
            match self.reads.remove(0) {
                Ok(chunk) => {
                    let n = chunk.len().min(buf.len());
                    buf[..n].copy_from_slice(&chunk[..n]);
                    Ok(n)
                }
                Err(error) => Err(error),
            }
        }
    }

    impl Write for ScriptedIo {
        fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
            if self.writes.is_empty() {
                self.written.extend_from_slice(buf);
                return Ok(buf.len());
            }
            match self.writes.remove(0) {
                Ok(n) => {
                    let n = n.min(buf.len());
                    self.written.extend_from_slice(&buf[..n]);
                    Ok(n)
                }
                Err(error) => Err(error),
            }
        }

        fn flush(&mut self) -> io::Result<()> {
            Ok(())
        }
    }

    #[test]
    fn read_some_enforces_buffer_limit_and_handles_transient_errors() {
        let mut io = ScriptedIo {
            reads: vec![
                Err(io::Error::new(io::ErrorKind::WouldBlock, "wait")),
                Err(io::Error::new(io::ErrorKind::Interrupted, "retry")),
                Ok(vec![7; 32]),
                Ok(vec![]),
            ],
            writes: vec![],
            written: vec![],
        };
        let mut buf = Vec::new();
        assert!(read_some(&mut io, &mut buf).unwrap());
        assert!(buf.is_empty());
        assert!(read_some(&mut io, &mut buf).unwrap());
        assert!(buf.is_empty());
        assert!(read_some(&mut io, &mut buf).unwrap());
        assert_eq!(buf.len(), 32);
        // EOF signals closed stream.
        assert!(!read_some(&mut io, &mut buf).unwrap());

        // Buffer at BUFFER_LIMIT must not read further bytes.
        let mut full = vec![1u8; BUFFER_LIMIT];
        let mut err_reader = ScriptedIo {
            reads: vec![Err(io::Error::new(io::ErrorKind::BrokenPipe, "boom"))],
            writes: vec![],
            written: vec![],
        };
        assert!(read_some(&mut err_reader, &mut full).unwrap());
        assert_eq!(full.len(), BUFFER_LIMIT);

        // Buffer near BUFFER_LIMIT caps read slice to remaining capacity.
        let mut almost_full = vec![1u8; BUFFER_LIMIT - 4];
        let mut big_reader = ScriptedIo {
            reads: vec![Ok(vec![9u8; 64])],
            writes: vec![],
            written: vec![],
        };
        assert!(read_some(&mut big_reader, &mut almost_full).unwrap());
        assert_eq!(almost_full.len(), BUFFER_LIMIT);

        // Fatal error propagates.
        let mut fatal = ScriptedIo {
            reads: vec![Err(io::Error::new(io::ErrorKind::ConnectionReset, "reset"))],
            writes: vec![],
            written: vec![],
        };
        let mut empty = Vec::new();
        assert_eq!(
            read_some(&mut fatal, &mut empty).unwrap_err().kind(),
            io::ErrorKind::ConnectionReset
        );
    }

    #[test]
    fn write_some_handles_empty_partial_transient_zero_and_fatal_errors() {
        let mut writer = ScriptedIo {
            reads: vec![],
            writes: vec![
                Err(io::Error::new(io::ErrorKind::WouldBlock, "wait")),
                Err(io::Error::new(io::ErrorKind::Interrupted, "retry")),
                Ok(2),
                Ok(0),
                Err(io::Error::new(io::ErrorKind::BrokenPipe, "pipe")),
            ],
            written: vec![],
        };
        let mut empty = Vec::new();
        write_some(&mut writer, &mut empty).unwrap();

        let mut buf = b"hello".to_vec();
        write_some(&mut writer, &mut buf).unwrap();
        assert_eq!(buf, b"hello");
        write_some(&mut writer, &mut buf).unwrap();
        assert_eq!(buf, b"hello");
        write_some(&mut writer, &mut buf).unwrap();
        assert_eq!(writer.written, b"he");
        assert_eq!(buf, b"llo");
        assert_eq!(
            write_some(&mut writer, &mut buf).unwrap_err().kind(),
            io::ErrorKind::WriteZero
        );
        assert_eq!(
            write_some(&mut writer, &mut buf).unwrap_err().kind(),
            io::ErrorKind::BrokenPipe
        );
    }

    #[test]
    fn pump_flushes_remote_to_client_on_remote_eof_and_propagates_channel_error() {
        let (mut client, local) = pair();
        let (mut remote, mut channel) = pair();
        local.set_nonblocking(true).unwrap();
        channel.set_nonblocking(true).unwrap();
        client
            .set_read_timeout(Some(Duration::from_secs(2)))
            .unwrap();
        let stop = Arc::new(AtomicBool::new(false));
        let signal = Arc::clone(&stop);
        let worker = thread::spawn(move || pump(&mut channel, local, &signal).unwrap());
        let expected = vec![0x5A; 32 * 1024];
        remote.write_all(&expected).unwrap();
        remote.shutdown(std::net::Shutdown::Write).unwrap();
        let mut actual = vec![0; expected.len()];
        client.read_exact(&mut actual).unwrap();
        assert_eq!(actual, expected);
        worker.join().unwrap();

        // Channel error propagates out of pump.
        let (_client2, local2) = pair();
        local2.set_nonblocking(true).unwrap();
        let mut broken = ScriptedIo {
            reads: vec![Err(io::Error::new(io::ErrorKind::BrokenPipe, "broken"))],
            writes: vec![],
            written: vec![],
        };
        let err = pump(&mut broken, local2, &AtomicBool::new(false)).unwrap_err();
        assert_eq!(err.kind(), io::ErrorKind::BrokenPipe);
    }

    #[test]
    fn stalled_remote_write_drain_is_bounded() {
        struct StalledIo;
        impl Read for StalledIo {
            fn read(&mut self, _buf: &mut [u8]) -> io::Result<usize> {
                Ok(0)
            }
        }
        impl Write for StalledIo {
            fn write(&mut self, _buf: &[u8]) -> io::Result<usize> {
                Err(io::Error::new(io::ErrorKind::WouldBlock, "stalled"))
            }
            fn flush(&mut self) -> io::Result<()> {
                Ok(())
            }
        }

        let (mut client, local) = pair();
        local.set_nonblocking(true).unwrap();
        client.write_all(b"pending").unwrap();
        client.shutdown(std::net::Shutdown::Write).unwrap();
        let stop = AtomicBool::new(false);
        let started = Instant::now();
        let mut stalled = StalledIo;
        pump_with_drain_timeout(&mut stalled, local, &stop, Duration::from_millis(20)).unwrap();
        assert!(started.elapsed() < Duration::from_millis(500));
    }
}
