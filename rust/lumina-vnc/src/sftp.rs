use std::io::{Read, Write};
use std::net::TcpStream;
use std::path::Path;
use std::time::Duration;

use lumina_core::error::{LuminaError, Result};

use crate::protocol::SshTunnelOptions;

pub struct SftpClient {
    session: ssh2::Session,
}

impl SftpClient {
    pub fn connect(config: &SshTunnelOptions) -> Result<Self> {
        let addr = format!("{}:{}", config.host, config.port);
        let tcp = TcpStream::connect_timeout(
            &addr.parse().map_err(|error: std::net::AddrParseError| {
                LuminaError::Transport(error.to_string())
            })?,
            Duration::from_secs(15),
        )
        .map_err(|error| LuminaError::Transport(format!("SFTP SSH connect failed: {error}")))?;

        let mut session = ssh2::Session::new().map_err(|error| {
            LuminaError::Transport(format!("SFTP session init failed: {error}"))
        })?;
        session.set_tcp_stream(tcp);
        session
            .handshake()
            .map_err(|error| LuminaError::Transport(format!("SFTP handshake failed: {error}")))?;

        if let Some(path) = config.private_key_path.as_deref() {
            session
                .userauth_pubkey_file(
                    &config.username,
                    None,
                    Path::new(path),
                    config.password.as_deref(),
                )
                .map_err(|error| {
                    LuminaError::Transport(format!("SFTP key auth failed: {error}"))
                })?;
        } else if let Some(password) = config.password.as_deref() {
            session
                .userauth_password(&config.username, password)
                .map_err(|error| {
                    LuminaError::Transport(format!("SFTP password auth failed: {error}"))
                })?;
        } else {
            return Err(LuminaError::Other(
                "SFTP requires SSH password or private key".into(),
            ));
        }

        if !session.authenticated() {
            return Err(LuminaError::Other("SFTP SSH authentication failed".into()));
        }
        Ok(Self { session })
    }

    pub fn list_directory(&self, path: &str) -> Result<Vec<SftpEntry>> {
        let sftp = self
            .session
            .sftp()
            .map_err(|error| LuminaError::Transport(format!("SFTP subsystem failed: {error}")))?;
        let mut dir = sftp
            .opendir(path)
            .map_err(|error| LuminaError::Transport(format!("SFTP opendir failed: {error}")))?;
        let mut entries = Vec::new();
        loop {
            match dir.readdir() {
                Ok((path_buf, stat)) => {
                    let name = path_buf
                        .file_name()
                        .and_then(|value| value.to_str())
                        .unwrap_or("")
                        .to_string();
                    if name.is_empty() || name == "." || name == ".." {
                        continue;
                    }
                    let full_path = if path.ends_with('/') {
                        format!("{path}{name}")
                    } else {
                        format!("{path}/{name}")
                    };
                    entries.push(SftpEntry {
                        name,
                        path: full_path,
                        is_dir: stat.is_dir(),
                        size_bytes: stat.size.unwrap_or(0),
                    });
                }
                Err(error) => {
                    let message = error.to_string();
                    if message.contains("EOF") {
                        break;
                    }
                    return Err(LuminaError::Transport(format!(
                        "SFTP readdir failed: {error}"
                    )));
                }
            }
        }
        entries.sort_by_key(|a| a.name.to_lowercase());
        Ok(entries)
    }

    pub fn read_bytes(&self, remote_path: &str, max_bytes: u64) -> Result<Vec<u8>> {
        let sftp = self
            .session
            .sftp()
            .map_err(|error| LuminaError::Transport(format!("SFTP subsystem failed: {error}")))?;
        let mut remote = sftp
            .open(remote_path)
            .map_err(|error| LuminaError::Transport(format!("SFTP open failed: {error}")))?;
        let mut out = Vec::new();
        let mut buffer = [0u8; 64 * 1024];
        loop {
            let read = remote
                .read(&mut buffer)
                .map_err(|error| LuminaError::Transport(error.to_string()))?;
            if read == 0 {
                break;
            }
            if out.len() + read > max_bytes as usize {
                return Err(LuminaError::Other("SFTP file exceeds size limit".into()));
            }
            out.extend_from_slice(&buffer[..read]);
        }
        Ok(out)
    }

    pub fn download(&self, remote_path: &str, local_path: &Path) -> Result<u64> {
        let sftp = self
            .session
            .sftp()
            .map_err(|error| LuminaError::Transport(format!("SFTP subsystem failed: {error}")))?;
        let mut remote = sftp
            .open(remote_path)
            .map_err(|error| LuminaError::Transport(format!("SFTP open failed: {error}")))?;
        download_from_reader(&mut remote, local_path)
    }

    pub fn exec(&self, command: &str) -> Result<(i32, String)> {
        let mut channel = self
            .session
            .channel_session()
            .map_err(|error| LuminaError::Transport(format!("SSH channel failed: {error}")))?;
        channel
            .exec(command)
            .map_err(|error| LuminaError::Transport(format!("SSH exec failed: {error}")))?;
        let mut stdout = String::new();
        channel
            .read_to_string(&mut stdout)
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        channel.wait_close().map_err(|error| {
            LuminaError::Transport(format!("SSH channel close failed: {error}"))
        })?;
        let status = channel.exit_status().unwrap_or(-1);
        Ok((status, stdout))
    }

    pub fn upload_bytes(&self, data: &[u8], remote_path: &str) -> Result<u64> {
        let sftp = self
            .session
            .sftp()
            .map_err(|error| LuminaError::Transport(format!("SFTP subsystem failed: {error}")))?;
        let mut remote = sftp
            .create(Path::new(remote_path))
            .map_err(|error| LuminaError::Transport(format!("SFTP create failed: {error}")))?;
        remote
            .write_all(data)
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        Ok(data.len() as u64)
    }

    pub fn upload(&self, local_path: &Path, remote_path: &str) -> Result<u64> {
        let sftp = self
            .session
            .sftp()
            .map_err(|error| LuminaError::Transport(format!("SFTP subsystem failed: {error}")))?;
        let mut local = std::fs::File::open(local_path)
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        let mut remote = sftp
            .create(Path::new(remote_path))
            .map_err(|error| LuminaError::Transport(format!("SFTP create failed: {error}")))?;
        let mut buffer = [0u8; 64 * 1024];
        let mut total = 0u64;
        loop {
            let read = local
                .read(&mut buffer)
                .map_err(|error| LuminaError::Transport(error.to_string()))?;
            if read == 0 {
                break;
            }
            remote
                .write_all(&buffer[..read])
                .map_err(|error| LuminaError::Transport(error.to_string()))?;
            total += read as u64;
        }
        Ok(total)
    }
}

fn download_from_reader(remote: &mut impl Read, local_path: &Path) -> Result<u64> {
    lumina_core::received_download::save_received_file(remote, local_path)
}

#[derive(Debug, Clone)]
pub struct SftpEntry {
    pub name: String,
    pub path: String,
    pub is_dir: bool,
    pub size_bytes: u64,
}

#[cfg(test)]
mod download_tests {
    use std::fs;
    use std::io::{self, Cursor, Read};
    use std::path::PathBuf;
    use std::sync::atomic::{AtomicU64, Ordering};

    use super::download_from_reader;

    static NEXT_DIRECTORY: AtomicU64 = AtomicU64::new(0);

    struct Scratch(PathBuf);

    impl Scratch {
        fn new() -> Self {
            let sequence = NEXT_DIRECTORY.fetch_add(1, Ordering::Relaxed);
            let path = std::env::temp_dir().join(format!(
                "lumina-sftp-download-test-{}-{sequence}",
                std::process::id()
            ));
            fs::create_dir(&path).expect("exclusive test directory");
            Self(path)
        }

        fn destination(&self) -> PathBuf {
            self.0.join("received.bin")
        }

        fn assert_empty(&self) {
            assert_eq!(fs::read_dir(&self.0).unwrap().count(), 0);
        }
    }

    impl Drop for Scratch {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    struct ObservedRead<F> {
        source: Cursor<Vec<u8>>,
        observe: F,
        observed: bool,
    }

    impl<F: FnMut()> Read for ObservedRead<F> {
        fn read(&mut self, bytes: &mut [u8]) -> io::Result<usize> {
            if !self.observed {
                self.observed = true;
                (self.observe)();
            }
            self.source.read(bytes)
        }
    }

    struct FailingRead {
        first_read: bool,
    }

    impl Read for FailingRead {
        fn read(&mut self, bytes: &mut [u8]) -> io::Result<usize> {
            if self.first_read {
                self.first_read = false;
                bytes[..7].copy_from_slice(b"partial");
                Ok(7)
            } else {
                Err(io::Error::new(
                    io::ErrorKind::ConnectionReset,
                    "test disconnect",
                ))
            }
        }
    }

    #[test]
    fn successful_download_publishes_exact_bytes() {
        let scratch = Scratch::new();
        let path = scratch.destination();
        let data: Vec<u8> = (0..160_003).map(|value| (value % 251) as u8).collect();
        assert_eq!(
            download_from_reader(&mut Cursor::new(&data), &path).unwrap(),
            data.len() as u64
        );
        assert_eq!(fs::read(&path).unwrap(), data);
        assert_eq!(fs::read_dir(&scratch.0).unwrap().count(), 1);
    }

    #[test]
    fn empty_download_publishes_an_empty_file() {
        let scratch = Scratch::new();
        let path = scratch.destination();
        assert_eq!(download_from_reader(&mut io::empty(), &path).unwrap(), 0);
        assert_eq!(fs::read(&path).unwrap(), b"");
        assert_eq!(fs::read_dir(&scratch.0).unwrap().count(), 1);
    }

    #[test]
    fn existing_download_is_preserved_instead_of_completed_again() {
        let scratch = Scratch::new();
        let path = scratch.destination();
        fs::write(&path, b"previous complete file").unwrap();
        let result = download_from_reader(&mut Cursor::new(b"new download"), &path);
        assert!(
            result.is_err(),
            "a repeated filename must not silently replace a received file"
        );
        assert_eq!(fs::read(&path).unwrap(), b"previous complete file");
        assert_eq!(fs::read_dir(&scratch.0).unwrap().count(), 1);
    }

    #[cfg(unix)]
    #[test]
    fn existing_symlink_and_its_target_are_preserved() {
        let scratch = Scratch::new();
        let path = scratch.destination();
        let target = scratch.0.join("unrelated.bin");
        fs::write(&target, b"unrelated file").unwrap();
        std::os::unix::fs::symlink(&target, &path).unwrap();
        let result = download_from_reader(&mut Cursor::new(b"new download"), &path);
        assert!(
            result.is_err(),
            "a received filename must not follow an existing symlink"
        );
        assert!(
            fs::symlink_metadata(&path)
                .unwrap()
                .file_type()
                .is_symlink()
        );
        assert_eq!(fs::read(&target).unwrap(), b"unrelated file");
    }

    #[test]
    fn interrupted_remote_read_removes_only_its_partial() {
        let scratch = Scratch::new();
        let path = scratch.destination();
        let result = download_from_reader(&mut FailingRead { first_read: true }, &path);
        assert!(result.is_err());
        assert!(
            !path.exists(),
            "failed download must not leave a visible partial"
        );
        scratch.assert_empty();
    }

    #[test]
    fn final_name_is_not_visible_during_the_read() {
        let scratch = Scratch::new();
        let path = scratch.destination();
        let mut visible_while_reading = None;
        {
            let mut source = ObservedRead {
                source: Cursor::new(b"complete file".to_vec()),
                observe: || {
                    visible_while_reading = Some(path.exists());
                },
                observed: false,
            };
            assert_eq!(download_from_reader(&mut source, &path).unwrap(), 13);
        }
        assert_eq!(
            visible_while_reading,
            Some(false),
            "publish only after all bytes and sync succeed"
        );
        assert_eq!(fs::read(&path).unwrap(), b"complete file");
    }

    #[test]
    fn final_name_created_during_download_is_preserved() {
        let scratch = Scratch::new();
        let path = scratch.destination();
        let mut source = ObservedRead {
            source: Cursor::new(b"new download".to_vec()),
            observe: || {
                fs::write(&path, b"other owner").unwrap();
            },
            observed: false,
        };
        let result = download_from_reader(&mut source, &path);
        assert!(
            result.is_err(),
            "commit must refuse a destination that appeared during the transfer"
        );
        assert_eq!(fs::read(&path).unwrap(), b"other owner");
        assert_eq!(fs::read_dir(&scratch.0).unwrap().count(), 1);
    }

    #[cfg(unix)]
    #[test]
    fn symlink_created_during_download_is_not_followed_or_completed() {
        let scratch = Scratch::new();
        let path = scratch.destination();
        let target = scratch.0.join("unrelated.bin");
        fs::write(&target, b"unrelated file").unwrap();
        let mut source = ObservedRead {
            source: Cursor::new(b"new download".to_vec()),
            observe: || {
                // The original writer has already exposed a final partial;
                // the fixed writer has not created that final path yet.
                if path.exists() {
                    fs::remove_file(&path).unwrap();
                }
                std::os::unix::fs::symlink(&target, &path).unwrap();
            },
            observed: false,
        };
        let result = download_from_reader(&mut source, &path);
        assert!(
            result.is_err(),
            "a newly introduced symlink is not a completed receive path"
        );
        assert!(
            fs::symlink_metadata(&path)
                .unwrap()
                .file_type()
                .is_symlink()
        );
        assert_eq!(fs::read(&target).unwrap(), b"unrelated file");
        assert_eq!(fs::read_dir(&scratch.0).unwrap().count(), 2);
    }

    #[test]
    fn panicking_reader_cleans_the_owned_partial_during_unwind() {
        struct PanickingRead;
        impl Read for PanickingRead {
            fn read(&mut self, _bytes: &mut [u8]) -> io::Result<usize> {
                panic!("test aborted reader");
            }
        }
        let scratch = Scratch::new();
        let path = scratch.destination();
        let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            download_from_reader(&mut PanickingRead, &path)
        }));
        assert!(result.is_err());
        assert!(
            !path.exists(),
            "unwinding the operation must retire its partial"
        );
        scratch.assert_empty();
    }

    // The real method opens SSH and passes that reader into this exact writer.
    // These tests exercise real local files and controlled reader failures;
    // they do not claim a physical SSH/network reproduction.
}
