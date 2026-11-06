//! Bounded full-duplex bridge from libssh2's nonblocking channel to Tokio I/O.
use std::io::{self, Read, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::{
    Arc,
    atomic::{AtomicBool, Ordering},
};
use std::thread::{self, JoinHandle};
use std::time::Duration;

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
fn pump(
    channel: &mut (impl Read + Write),
    mut socket: TcpStream,
    stop: &AtomicBool,
) -> io::Result<()> {
    let mut to_remote = Vec::new();
    let mut to_client = Vec::new();
    let mut closing = false;
    while !stop.load(Ordering::Acquire) {
        if !closing {
            let client_open = read_some(&mut socket, &mut to_remote)?;
            let remote_open = read_some(channel, &mut to_client)?;
            closing = !client_open || !remote_open;
        }
        write_some(channel, &mut to_remote)?;
        write_some(&mut socket, &mut to_client)?;
        if closing && to_remote.is_empty() && to_client.is_empty() {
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
}
