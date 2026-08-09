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
        if let Some(parent) = local_path.parent() {
            std::fs::create_dir_all(parent)
                .map_err(|error| LuminaError::Transport(error.to_string()))?;
        }
        let mut local = std::fs::File::create(local_path)
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        let mut buffer = [0u8; 64 * 1024];
        let mut total = 0u64;
        loop {
            let read = remote
                .read(&mut buffer)
                .map_err(|error| LuminaError::Transport(error.to_string()))?;
            if read == 0 {
                break;
            }
            local
                .write_all(&buffer[..read])
                .map_err(|error| LuminaError::Transport(error.to_string()))?;
            total += read as u64;
        }
        Ok(total)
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

#[derive(Debug, Clone)]
pub struct SftpEntry {
    pub name: String,
    pub path: String,
    pub is_dir: bool,
    pub size_bytes: u64,
}
