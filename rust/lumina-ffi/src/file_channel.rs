use std::collections::HashMap;
use std::fs::{self, File};
use std::io::Read;
use std::net::SocketAddr;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::thread;

use lumina_core::control::{
    ControlMessage, FileStartPayload, FILE_CHUNK_SIZE, MSG_CLIPBOARD, MSG_FILE_ACK, MSG_FILE_CHUNK,
    MSG_FILE_START, MSG_VIEWER_VIDEO,
};
use lumina_core::file_transfer::{
    finish_transfer, register_incoming_transfer,
    set_incoming_directory as configure_incoming_directory, transfer_total_bytes,
    write_incoming_chunk,
};
use lumina_transport::quic::{ControlRecvHalf, ControlSendHalf, QuicClient, QuicConfig};
use lumina_transport::tls;
use parking_lot::Mutex;

use crate::{client_handshake, send_control_message, FileTransferCallback, LuminaFfiError};

struct FileChannelState {
    runtime: Option<Arc<tokio::runtime::Runtime>>,
    /// Async-mutex seam shared with `engine::send_control_message`.
    control: Option<Arc<tokio::sync::Mutex<ControlSendHalf>>>,
    file_callback: Option<Arc<dyn FileTransferCallback>>,
    next_transfer_id: u64,
    upload_totals: HashMap<String, u64>,
    connected: bool,
}

impl Default for FileChannelState {
    fn default() -> Self {
        Self {
            runtime: None,
            control: None,
            file_callback: None,
            next_transfer_id: 1,
            upload_totals: HashMap::new(),
            connected: false,
        }
    }
}

static FILE_CHANNEL: std::sync::LazyLock<Mutex<FileChannelState>> =
    std::sync::LazyLock::new(|| Mutex::new(FileChannelState::default()));

fn require_file_channel_credential(credential: Option<String>) -> Result<String, LuminaFfiError> {
    match credential {
        Some(credential) if !credential.trim().is_empty() => Ok(credential),
        _ => Err(LuminaFfiError::AuthFailed),
    }
}

async fn authenticate_file_channel(
    control_stream: &mut lumina_transport::quic::ControlStream,
    credential: &str,
) -> Result<(), LuminaFfiError> {
    client_handshake(control_stream, credential.as_bytes())
        .await
        .map(|_| ())
        // Once the control stream is open, authentication failures are
        // intentionally reported uniformly. The credential is never included
        // in an error or log message, and callers cannot mistake a rejected
        // credential for an unauthenticated open channel.
        .map_err(|_| LuminaFfiError::AuthFailed)
}

fn spawn_file_channel_control_loop(
    mut control: ControlRecvHalf,
    file: Option<Arc<dyn FileTransferCallback>>,
) {
    thread::spawn(move || {
        let Ok(runtime) = tokio::runtime::Runtime::new() else {
            tracing::error!("failed to create VNC file-channel runtime");
            return;
        };
        runtime.block_on(async move {
            loop {
                let message = match control.recv_message().await {
                    Ok(message) => message,
                    Err(_) => break,
                };

                match message.kind {
                    MSG_FILE_START => {
                        if let Ok(start) = message.parse_file_start() {
                            if let Err(error) = register_incoming_transfer(&start) {
                                tracing::warn!("VNC file channel failed to register download: {error}");
                            } else if let Some(callback) = file.clone() {
                                callback.on_progress(start.transfer_id, 0, start.total_bytes);
                            }
                        }
                    }
                    MSG_FILE_ACK => {
                        if let (Some(callback), Ok(ack)) = (file.clone(), message.parse_file_ack()) {
                            let total = FILE_CHANNEL
                                .lock()
                                .upload_totals
                                .get(&ack.transfer_id)
                                .copied()
                                .unwrap_or(ack.bytes_received);
                            callback.on_progress(ack.transfer_id, ack.bytes_received, total);
                        }
                    }
                    MSG_FILE_CHUNK => {
                        if let Ok((transfer_id, offset, eof, data)) = message.parse_file_chunk() {
                            match write_incoming_chunk(&transfer_id, offset, &data) {
                                Ok(received) => {
                                    if let Some(callback) = file.clone() {
                                        let total = transfer_total_bytes(&transfer_id).unwrap_or(received);
                                        callback.on_progress(transfer_id.clone(), received, total);
                                    }
                                    if eof {
                                        if let Some(path) = finish_transfer(&transfer_id) {
                                            tracing::info!(
                                                "VNC file channel received {transfer_id} -> {}",
                                                path.display()
                                            );
                                        }
                                    }
                                }
                                Err(error) => {
                                    tracing::warn!(
                                        "VNC file channel failed to write chunk for {transfer_id}: {error}"
                                    );
                                }
                            }
                        }
                    }
                    MSG_CLIPBOARD | MSG_VIEWER_VIDEO => {}
                    other => tracing::trace!("VNC file channel ignoring message {other}"),
                }
            }
        });
    });
}

#[uniffi::export]
pub fn vnc_file_channel_open(
    host_addr: String,
    cert_path: String,
    credential: Option<String>,
) -> Result<(), LuminaFfiError> {
    if FILE_CHANNEL.lock().connected {
        return Err(LuminaFfiError::AlreadyConnected);
    }
    let credential = require_file_channel_credential(credential)?;

    let host: SocketAddr = host_addr
        .parse()
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;
    let cert_path = PathBuf::from(cert_path);
    let cert = tls::load_certificate(&cert_path).map_err(|_| LuminaFfiError::ConnectionFailed)?;

    let runtime =
        Arc::new(tokio::runtime::Runtime::new().map_err(|_| LuminaFfiError::ConnectionFailed)?);
    let client = QuicClient::with_trusted_cert(QuicConfig::default(), &cert)
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;
    let connection = runtime
        .block_on(client.connect(host))
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;

    // Open control first so the host can receive ClientHello and then open its
    // video stream. The file channel intentionally does not consume video.
    let mut control_stream = runtime
        .block_on(connection.open_control_stream())
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;
    runtime.block_on(authenticate_file_channel(&mut control_stream, &credential))?;
    runtime
        .block_on(lumina_transport::session_intent::client(
            &mut control_stream,
            true,
        ))
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;
    let _video_stream = runtime
        .block_on(connection.accept_video_stream())
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;
    let (control_sender, control_receiver) = control_stream.into_split();
    // Async-mutex seam (see engine::send_control_message).
    let control = Arc::new(tokio::sync::Mutex::new(control_sender));

    let file_callback = FILE_CHANNEL.lock().file_callback.clone();
    spawn_file_channel_control_loop(control_receiver, file_callback);

    let mut state = FILE_CHANNEL.lock();
    state.runtime = Some(runtime);
    state.control = Some(control);
    state.connected = true;
    Ok(())
}

#[uniffi::export]
pub fn vnc_file_channel_close() {
    let mut state = FILE_CHANNEL.lock();
    state.runtime = None;
    state.control = None;
    state.connected = false;
    state.upload_totals.clear();
}

#[uniffi::export]
pub fn vnc_file_channel_is_open() -> bool {
    FILE_CHANNEL.lock().connected
}

#[uniffi::export]
pub fn vnc_file_channel_set_incoming_directory(path: String) {
    let _ = configure_incoming_directory(Path::new(&path));
}

#[uniffi::export]
pub fn vnc_file_channel_start_progress_pump(callback: Box<dyn FileTransferCallback>) {
    let mut state = FILE_CHANNEL.lock();
    state.file_callback = Some(Arc::from(callback));
}

/// Stop the file progress pump for one session.
///
/// Clears the registered progress callback so no further `on_progress`
/// invocations reach the host app. The VNC file channel is process-global
/// (one relayed VNC session at a time), so the `session_id` identifies the
/// caller for logging only. Idempotent: stopping when no pump is running is
/// not an error, and stopping twice has the same effect as stopping once.
#[uniffi::export]
pub fn vnc_stop_file_progress_pump(session_id: String) {
    FILE_CHANNEL.lock().file_callback = None;
    tracing::debug!(
        "vnc file progress pump stopped (session {session_id}, idempotent)"
    );
}

#[uniffi::export]
pub fn vnc_file_channel_start_transfer(
    path: String,
    direction: String,
) -> Result<String, LuminaFfiError> {
    vnc_file_channel_start_transfer_to(path, direction, None)
}

#[uniffi::export]
pub fn vnc_file_channel_start_transfer_to(
    path: String,
    direction: String,
    remote_path: Option<String>,
) -> Result<String, LuminaFfiError> {
    if !Path::new(&path).is_file() {
        return Err(LuminaFfiError::FileTransfer);
    }

    let (runtime, control, transfer_id, file_name, total_bytes) = {
        let mut state = FILE_CHANNEL.lock();
        if !state.connected {
            return Err(LuminaFfiError::NotInitialized);
        }
        let runtime = state
            .runtime
            .clone()
            .ok_or(LuminaFfiError::NotInitialized)?;
        let control = state
            .control
            .clone()
            .ok_or(LuminaFfiError::NotInitialized)?;
        let transfer_id = format!("vnc_xfer_{}", state.next_transfer_id);
        state.next_transfer_id += 1;
        let file_name = Path::new(&path)
            .file_name()
            .and_then(|name| name.to_str())
            .unwrap_or("upload.bin")
            .to_string();
        let total_bytes = fs::metadata(&path)
            .map_err(|_| LuminaFfiError::FileTransfer)?
            .len();
        state.upload_totals.insert(transfer_id.clone(), total_bytes);
        (runtime, control, transfer_id, file_name, total_bytes)
    };

    let start = FileStartPayload {
        transfer_id: transfer_id.clone(),
        file_name,
        total_bytes,
        direction,
        remote_path,
    };

    let upload_path = path;
    let chunk_transfer_id = transfer_id.clone();
    let file_callback = FILE_CHANNEL.lock().file_callback.clone();

    thread::spawn(move || {
        let result: Result<(), LuminaFfiError> = (|| {
            let mut file = File::open(&upload_path).map_err(|_| LuminaFfiError::FileTransfer)?;
            let mut buffer = vec![0u8; FILE_CHUNK_SIZE];
            runtime.block_on(async {
                control
                    .lock()
                    .await
                    .send_message(&ControlMessage::file_start(&start))
                    .await
                    .map_err(|_| LuminaFfiError::FileTransfer)?;

                let mut offset = 0u64;
                loop {
                    let read_len = file
                        .read(&mut buffer)
                        .map_err(|_| LuminaFfiError::FileTransfer)?;
                    if read_len == 0 {
                        break;
                    }
                    let chunk = &buffer[..read_len];
                    let chunk_len = u64::try_from(read_len).unwrap_or(u64::MAX);
                    offset = offset.saturating_add(chunk_len);
                    let eof = offset >= total_bytes;
                    control
                        .lock()
                        .await
                        .send_message(&ControlMessage::file_chunk(
                            &chunk_transfer_id,
                            offset.saturating_sub(chunk_len),
                            chunk,
                            eof,
                        ))
                        .await
                        .map_err(|_| LuminaFfiError::FileTransfer)?;

                    if let Some(callback) = file_callback.clone() {
                        callback.on_progress(chunk_transfer_id.clone(), offset, total_bytes);
                    }
                    if eof {
                        break;
                    }
                }
                Ok(())
            })
        })();
        if let Err(error) = result {
            tracing::warn!("VNC file channel upload failed: {error}");
        }
    });

    Ok(transfer_id)
}

#[cfg(test)]
mod tests {
    use super::{authenticate_file_channel, require_file_channel_credential};
    use lumina_core::error::LuminaError;
    use lumina_transport::quic::{QuicClient, QuicConfig, QuicServer};
    use lumina_transport::server_handshake;
    use std::net::SocketAddr;

    const CREDENTIAL: &str = "vnc-file-channel-test-credential";

    fn loopback_config() -> QuicConfig {
        QuicConfig {
            bind_addr: "127.0.0.1:0"
                .parse::<SocketAddr>()
                .expect("loopback address"),
            ..QuicConfig::default()
        }
    }

    #[test]
    fn missing_or_blank_credentials_are_rejected_without_network_access() {
        assert!(require_file_channel_credential(None).is_err());
        assert!(require_file_channel_credential(Some(String::new())).is_err());
        assert!(require_file_channel_credential(Some(" \t\n".into())).is_err());
        assert_eq!(
            require_file_channel_credential(Some(CREDENTIAL.into())).unwrap(),
            CREDENTIAL
        );
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn matching_credential_is_accepted_by_the_file_channel_handshake() {
        let server = QuicServer::new(loopback_config()).expect("server bind");
        let server_addr = server.local_addr().expect("server address");
        let trusted_cert = server.identity().cert();

        let host = async {
            let connection = server.accept().await.expect("accept connection");
            let mut control = connection
                .accept_control_stream()
                .await
                .expect("accept control stream");
            let result = server_handshake(&mut control, CREDENTIAL.as_bytes()).await;
            if result.is_ok() {
                // Keep the stream alive long enough for the server proof to
                // reach the viewer before this test task drops the connection.
                tokio::time::sleep(std::time::Duration::from_millis(200)).await;
            }
            result
        };
        let viewer = async {
            let client = QuicClient::with_trusted_cert(loopback_config(), &trusted_cert)
                .expect("client bind");
            let connection = client.connect(server_addr).await.expect("connect");
            let mut control = connection
                .open_control_stream()
                .await
                .expect("open control stream");
            authenticate_file_channel(&mut control, CREDENTIAL).await
        };

        let (host_result, viewer_result) = tokio::join!(
            tokio::time::timeout(std::time::Duration::from_secs(5), host),
            tokio::time::timeout(std::time::Duration::from_secs(5), viewer),
        );
        assert!(host_result.expect("host handshake timed out").is_ok());
        assert!(viewer_result.expect("viewer handshake timed out").is_ok());
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn incorrect_credential_is_rejected_as_auth_failure() {
        let server = QuicServer::new(loopback_config()).expect("server bind");
        let server_addr = server.local_addr().expect("server address");
        let trusted_cert = server.identity().cert();

        let host = async {
            let connection = server.accept().await.expect("accept connection");
            let mut control = connection
                .accept_control_stream()
                .await
                .expect("accept control stream");
            server_handshake(&mut control, CREDENTIAL.as_bytes()).await
        };
        let viewer = async {
            let client = QuicClient::with_trusted_cert(loopback_config(), &trusted_cert)
                .expect("client bind");
            let connection = client.connect(server_addr).await.expect("connect");
            let mut control = connection
                .open_control_stream()
                .await
                .expect("open control stream");
            authenticate_file_channel(&mut control, "incorrect-credential").await
        };

        let (host_result, viewer_result) = tokio::join!(
            tokio::time::timeout(std::time::Duration::from_secs(5), host),
            tokio::time::timeout(std::time::Duration::from_secs(5), viewer),
        );
        assert!(matches!(
            host_result.expect("host handshake timed out"),
            Err(LuminaError::Auth(_))
        ));
        assert!(matches!(
            viewer_result.expect("viewer handshake timed out"),
            Err(super::LuminaFfiError::AuthFailed)
        ));
    }
}

#[uniffi::export]
pub fn vnc_file_channel_request_download(path: String) -> Result<String, LuminaFfiError> {
    let (runtime, control, transfer_id) = {
        let mut state = FILE_CHANNEL.lock();
        if !state.connected {
            return Err(LuminaFfiError::NotInitialized);
        }
        let runtime = state
            .runtime
            .clone()
            .ok_or(LuminaFfiError::NotInitialized)?;
        let control = state
            .control
            .clone()
            .ok_or(LuminaFfiError::NotInitialized)?;
        let transfer_id = format!("vnc_xfer_{}", state.next_transfer_id);
        state.next_transfer_id += 1;
        (runtime, control, transfer_id)
    };

    send_control_message(
        &runtime,
        &control,
        ControlMessage::file_download_request(path, transfer_id.clone()),
    )?;
    Ok(transfer_id)
}
