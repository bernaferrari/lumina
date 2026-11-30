use std::io::{Read, Write};
use std::path::Path;

use lumina_core::error::{LuminaError, Result};

use crate::protocol::SshTunnelOptions;

const MAX_SSH_EXEC_STDOUT_BYTES: usize = 1024 * 1024;
const MAX_SFTP_READ_BYTES: usize = 100 * 1024 * 1024;

pub struct SftpClient {
    session: ssh2::Session,
}

impl SftpClient {
    pub fn connect(config: &SshTunnelOptions) -> Result<Self> {
        let session = crate::tunnel::connect_session(
            &config.host,
            config.port,
            &config.username,
            config.password.as_deref(),
            config.private_key_path.as_deref(),
            config.host_key_fingerprint.as_deref(),
        )?;
        session.set_timeout(15_000);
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
        // Return one additional row so the viewer can mark a partial listing.
        while entries.len() <= 4096 {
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
        read_bounded_bytes(&mut remote, max_bytes)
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

    pub fn read_download<T>(
        &self,
        remote_path: &str,
        receive: impl FnOnce(&mut dyn Read, u64) -> Result<T>,
    ) -> Result<T> {
        let sftp = self.session.sftp().map_err(sftp_error)?;
        let mut file = sftp.open(remote_path).map_err(sftp_error)?;
        let size =
            file.stat().map_err(sftp_error)?.size.ok_or_else(|| {
                LuminaError::Other("SFTP server did not report a file size".into())
            })?;
        receive(&mut file, size)
    }

    pub fn exec(&self, command: &str) -> Result<(i32, String)> {
        let mut channel = self
            .session
            .channel_session()
            .map_err(|error| LuminaError::Transport(format!("SSH channel failed: {error}")))?;
        channel
            .handle_extended_data(ssh2::ExtendedData::Ignore)
            .map_err(|error| {
                LuminaError::Transport(format!("SSH channel stderr config failed: {error}"))
            })?;
        channel
            .exec(command)
            .map_err(|error| LuminaError::Transport(format!("SSH exec failed: {error}")))?;
        let stdout = read_bounded_string(&mut channel, MAX_SSH_EXEC_STDOUT_BYTES)?;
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
        let mut local =
            std::io::BufReader::with_capacity(64 * 1024, std::fs::File::open(local_path)?);
        let target = validate_remote_upload_target(remote_path)?;
        match sftp.lstat(target) {
            Ok(_) => return Err(std::io::Error::from(std::io::ErrorKind::AlreadyExists).into()),
            Err(error) if error.code() == ssh2::ErrorCode::SFTP(2) => {}
            Err(error) => return Err(sftp_error(error)),
        }
        let mut suffix = [0u8; 16];
        getrandom::fill(&mut suffix).map_err(|error| LuminaError::Other(error.to_string()))?;
        let temporary = target.with_file_name(format!(
            ".lumina-upload-{:032x}.part",
            u128::from_le_bytes(suffix)
        ));
        let mut remote = sftp
            .open_mode(
                &temporary,
                ssh2::OpenFlags::WRITE | ssh2::OpenFlags::EXCLUSIVE,
                0o600,
                ssh2::OpenType::File,
            )
            .map_err(sftp_error)?;
        let result = (|| {
            let total = std::io::copy(&mut local, &mut remote)?;
            remote.close().map_err(sftp_error)?;
            // None requests overwrite. Empty flags use the protocol's no-clobber rename.
            if let Err(error) = sftp.rename(&temporary, target, Some(ssh2::RenameFlags::empty())) {
                if sftp.lstat(target).is_ok() {
                    return Err(std::io::Error::from(std::io::ErrorKind::AlreadyExists).into());
                }
                return Err(sftp_error(error));
            }
            Ok(total)
        })();
        drop(remote);
        if result.is_err() {
            let _ = sftp.unlink(&temporary);
        }
        result
    }
}

fn read_bounded_string(reader: &mut impl Read, max_bytes: usize) -> Result<String> {
    let mut bytes = Vec::new();
    reader
        .take((max_bytes as u64).saturating_add(1))
        .read_to_end(&mut bytes)
        .map_err(|error| LuminaError::Transport(error.to_string()))?;
    if bytes.len() > max_bytes {
        return Err(LuminaError::Other(
            "SSH command output exceeds size limit".into(),
        ));
    }
    String::from_utf8(bytes).map_err(|error| LuminaError::Transport(error.to_string()))
}

fn read_bounded_bytes(reader: &mut impl Read, max_bytes: u64) -> Result<Vec<u8>> {
    let cap = usize::try_from(max_bytes)
        .unwrap_or(usize::MAX)
        .min(MAX_SFTP_READ_BYTES);
    let mut out = Vec::new();
    let mut buffer = [0u8; 64 * 1024];
    loop {
        let read = reader
            .read(&mut buffer)
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        if read == 0 {
            break;
        }
        if out
            .len()
            .checked_add(read)
            .is_none_or(|length| length > cap)
        {
            return Err(LuminaError::Other("SFTP file exceeds size limit".into()));
        }
        out.extend_from_slice(&buffer[..read]);
    }
    Ok(out)
}

fn validate_remote_upload_target(remote_path: &str) -> Result<&Path> {
    let target = Path::new(remote_path);
    let valid_name = target
        .file_name()
        .and_then(|name| name.to_str())
        .is_some_and(|name| !name.is_empty() && name != "." && name != "..");
    if remote_path.is_empty() || remote_path.ends_with('/') || !valid_name {
        return Err(LuminaError::InvalidInput(
            "SFTP upload target must include a file name".into(),
        ));
    }
    Ok(target)
}

fn sftp_error(error: ssh2::Error) -> LuminaError {
    LuminaError::Transport(error.to_string())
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

#[cfg(test)]
mod bounded_io_tests {
    use std::io::Cursor;

    use super::{
        MAX_SFTP_READ_BYTES, read_bounded_bytes, read_bounded_string, validate_remote_upload_target,
    };

    #[test]
    fn read_bounded_string_accepts_within_limit() {
        assert_eq!(
            read_bounded_string(&mut Cursor::new(b"hello".to_vec()), 5).unwrap(),
            "hello"
        );
    }

    #[test]
    fn read_bounded_string_rejects_over_limit() {
        let error = read_bounded_string(&mut Cursor::new(b"hello!".to_vec()), 5).unwrap_err();
        assert!(error.to_string().contains("output exceeds size limit"));
    }

    #[test]
    fn read_bounded_bytes_accepts_exact_limit() {
        assert_eq!(
            read_bounded_bytes(&mut Cursor::new(vec![7; 128]), 128).unwrap(),
            vec![7; 128]
        );
    }

    #[test]
    fn read_bounded_bytes_rejects_over_limit() {
        let error = read_bounded_bytes(&mut Cursor::new(vec![7; 129]), 128).unwrap_err();
        assert!(error.to_string().contains("file exceeds size limit"));
    }

    #[test]
    fn read_bounded_bytes_caps_u64_max_at_sftp_limit() {
        let cap = usize::try_from(u64::MAX)
            .unwrap_or(usize::MAX)
            .min(MAX_SFTP_READ_BYTES);
        assert_eq!(cap, MAX_SFTP_READ_BYTES);
        let error =
            read_bounded_bytes(&mut Cursor::new(vec![1; MAX_SFTP_READ_BYTES + 1]), u64::MAX)
                .unwrap_err();
        assert!(error.to_string().contains("file exceeds size limit"));
    }

    #[test]
    fn validate_remote_upload_target_accepts_file_paths() {
        assert_eq!(
            validate_remote_upload_target("/tmp/report.txt").unwrap(),
            std::path::Path::new("/tmp/report.txt")
        );
    }

    #[test]
    fn validate_remote_upload_target_rejects_empty_trailing_dot_and_parent() {
        for path in ["", "/tmp/", "..", "."] {
            assert!(
                validate_remote_upload_target(path).is_err(),
                "accepted {path:?}"
            );
        }
    }
}
