//! Remote file browser and transfer over the control channel.

use std::fs::{self, File};
use std::io::Read;
use std::path::{Path, PathBuf};
use std::thread;

use lumina_core::control::{ControlMessage, FileStartPayload, FILE_CHUNK_SIZE};
use lumina_core::file_transfer::{
    set_incoming_directory as configure_incoming_directory, FileChunker,
};

use crate::engine::{send_control_message, SessionLease, ENGINE};
use crate::errors::LuminaFfiError;
use crate::transport_registry::{NativeTransportKind, TransportLease};
use crate::types::{to_remote_listing, LuminaRemoteDirListing};
use lumina_transport::quic::ControlSendHalf;
use std::sync::Arc;

#[cfg(test)]
mod tests;

/// Fetch a directory through one captured direct-QUIC session. The pending
/// response is stored on that session rather than on the active compatibility
/// facade, so another viewer cannot consume or clear it.
pub(crate) fn fetch_remote_directory_for(
    session: &SessionLease,
    path: String,
) -> Result<LuminaRemoteDirListing, LuminaFfiError> {
    #[cfg(feature = "webrtc")]
    if crate::webrtc_transport::is_connected_for(session) {
        return crate::webrtc_transport::fetch_remote_directory_for(session, path)
            .map(to_remote_listing);
    }
    let (runtime, control, response) = {
        let mut registry = ENGINE.lock();
        registry
            .with_session_mut(session, |state| {
                let runtime = state
                    .runtime
                    .clone()
                    .ok_or(LuminaFfiError::NotInitialized)?;
                let control = state
                    .control_stream
                    .clone()
                    .ok_or(LuminaFfiError::NotInitialized)?;
                let (sender, response) = std::sync::mpsc::channel();
                state.pending_directory_response = Some(sender);
                Ok::<_, LuminaFfiError>((runtime, control, response))
            })
            .ok_or(LuminaFfiError::NotInitialized)??
    };

    if let Err(error) = send_control_message(&runtime, &control, ControlMessage::list_dir(path)) {
        let _ = ENGINE.lock().with_session_mut(session, |state| {
            state.pending_directory_response = None;
        });
        return Err(error);
    }
    let listing = response
        .recv_timeout(std::time::Duration::from_secs(3))
        .map_err(|_| {
            let _ = ENGINE.lock().with_session_mut(session, |state| {
                state.pending_directory_response = None;
            });
            LuminaFfiError::Transport
        })?;
    Ok(to_remote_listing(listing))
}

pub(crate) fn file_transfers_for(
    session: &SessionLease,
) -> Result<Vec<crate::types::LuminaFileTransfer>, LuminaFfiError> {
    let tasks = ENGINE
        .lock()
        .with_session(session, |state| state.file_tasks.clone())
        .ok_or(LuminaFfiError::NotInitialized)?;
    Ok(tasks.snapshot())
}

fn next_id(session: &SessionLease) -> String {
    use std::sync::atomic::{AtomicU64, Ordering};
    static NEXT: AtomicU64 = AtomicU64::new(1);
    format!(
        "xfer_{}_{}",
        session.generation(),
        NEXT.fetch_add(1, Ordering::Relaxed)
    )
}

pub(crate) fn request_remote_file_download_for(
    session: &SessionLease,
    path: String,
) -> Result<String, LuminaFfiError> {
    let sender = FileControlSender::capture(session)?;
    let tasks = ENGINE
        .lock()
        .with_session(session, |state| state.file_tasks.clone())
        .ok_or(LuminaFfiError::NotInitialized)?;
    let id = next_id(session);
    let task = tasks.admit(
        crate::types::LuminaFileTransfer {
            transfer_id: id.clone(),
            bytes_transferred: 0,
            total_bytes: 0,
            state: crate::types::LuminaFileTransferState::Pending,
            error: None,
            file_name: Path::new(&path)
                .file_name()
                .and_then(|name| name.to_str())
                .unwrap_or("download")
                .into(),
            direction: crate::types::LuminaFileTransferDirection::Download,
            can_cancel: true,
        },
        sender.transport.clone(),
        false,
    )?;
    if let Err(error) = sender.send(ControlMessage::file_download_request(path, id.clone())) {
        tasks.failed(
            &task,
            crate::types::LuminaFileTransferState::Interrupted,
            crate::types::LuminaFileTransferFailure::Disconnected,
        );
        return Err(error);
    }
    thread::spawn(move || tasks.wait_terminal(&task));
    Ok(id)
}

pub(crate) fn start_file_transfer_for(
    session: &SessionLease,
    path: String,
    direction: String,
    remote_path: Option<String>,
) -> Result<String, LuminaFfiError> {
    use crate::types::{
        LuminaFileTransfer, LuminaFileTransferDirection as Direction,
        LuminaFileTransferFailure as Failure, LuminaFileTransferState as State,
    };
    if !direction.eq_ignore_ascii_case("upload") {
        return Err(LuminaFfiError::InvalidInput(
            "Use request download for a remote file".into(),
        ));
    }
    // Open the real source before admission; picker staging may be retired after return.
    let mut source = File::open(&path).map_err(|_| LuminaFfiError::FileTransfer)?;
    let metadata = source
        .metadata()
        .map_err(|_| LuminaFfiError::FileTransfer)?;
    if !metadata.is_file() {
        return Err(LuminaFfiError::FileTransfer);
    }
    let sender = FileControlSender::capture(session)?;
    let tasks = ENGINE
        .lock()
        .with_session(session, |state| state.file_tasks.clone())
        .ok_or(LuminaFfiError::NotInitialized)?;
    let id = next_id(session);
    let file_name = Path::new(&path)
        .file_name()
        .and_then(|name| name.to_str())
        .unwrap_or("upload.bin")
        .to_string();
    let start = FileStartPayload {
        transfer_id: id.clone(),
        file_name: file_name.clone(),
        total_bytes: metadata.len(),
        direction,
        remote_path,
    };
    let task = tasks.admit(
        LuminaFileTransfer {
            transfer_id: id.clone(),
            bytes_transferred: 0,
            total_bytes: metadata.len(),
            state: State::Pending,
            error: None,
            file_name,
            direction: Direction::Upload,
            can_cancel: true,
        },
        sender.transport.clone(),
        true,
    )?;
    thread::spawn(move || {
        let result = send_upload_reader(&mut source, &start, sender.chunk_size(), |message| {
            if task.cancelled() {
                return Err(LuminaFfiError::FileTransfer);
            }
            sender.send(message)
        });
        // Release source handles before any terminal callback permits staging deletion.
        drop(source);
        if let Err(error) = result {
            if !task.transport.is_active() {
                tasks.failed(&task, State::Interrupted, Failure::Disconnected);
            } else if !task.cancelled() {
                let failure = if matches!(error, LuminaFfiError::FileTransfer) {
                    Failure::SourceReadFailed
                } else if matches!(error, LuminaFfiError::Timeout(_)) {
                    Failure::TimedOut
                } else {
                    Failure::Disconnected
                };
                let _ = sender.send(ControlMessage::file_transfer_cancel(task.id()));
                tasks.failed(&task, State::Failed, failure);
            }
        }
        tasks.worker_finished(&task);
        tasks.wait_terminal(&task);
    });
    Ok(id)
}

pub(crate) fn cancel_file_transfer_for(
    session: &SessionLease,
    id: String,
) -> Result<(), LuminaFfiError> {
    let sender = FileControlSender::capture(session)?;
    let tasks = ENGINE
        .lock()
        .with_session(session, |state| state.file_tasks.clone())
        .ok_or(LuminaFfiError::NotInitialized)?;
    let task = tasks.find(&id).ok_or(LuminaFfiError::FileTransfer)?;
    if task.transport.generation() != sender.transport.generation() {
        return Err(LuminaFfiError::NotInitialized);
    }
    tasks.cancel(&id)?;
    if let Err(error) = sender.send(ControlMessage::file_transfer_cancel(id)) {
        tasks.failed(
            &task,
            crate::types::LuminaFileTransferState::Interrupted,
            crate::types::LuminaFileTransferFailure::Disconnected,
        );
        return Err(error);
    }
    Ok(())
}

enum FileControlWriter {
    Quic(Arc<tokio::sync::Mutex<ControlSendHalf>>),
    #[cfg(feature = "webrtc")]
    WebRtc(crate::webrtc_transport::WebRtcFileSender),
}

/// A transfer's writer and transport are captured before the worker is queued.
/// A reconnect can retire them, never substitute another stream between chunks.
struct FileControlSender {
    runtime: Arc<tokio::runtime::Runtime>,
    transport: TransportLease,
    writer: FileControlWriter,
}

impl FileControlSender {
    fn capture(session: &SessionLease) -> Result<Self, LuminaFfiError> {
        let (transport, runtime, control, bound_transport, file_status) = ENGINE
            .lock()
            .with_session(session, |state| {
                (
                    state
                        .transport_lease(NativeTransportKind::WebRtc)
                        .or_else(|| state.transport_lease(NativeTransportKind::Quic)),
                    state.runtime.clone(),
                    state.control_stream.clone(),
                    state.control_transport.clone(),
                    state
                        .quic_connection
                        .as_ref()
                        .is_some_and(|connection| connection.file_transfer_status_enabled()),
                )
            })
            .ok_or(LuminaFfiError::NotInitialized)?;
        let transport = transport.ok_or(LuminaFfiError::NotInitialized)?;
        if !crate::engine::transport_is_current(&transport) {
            return Err(LuminaFfiError::NotInitialized);
        }
        #[cfg(feature = "webrtc")]
        if transport.kind() == NativeTransportKind::WebRtc {
            let (runtime, writer) = crate::webrtc_transport::file_sender_for(session, &transport)?;
            return Ok(Self {
                runtime,
                transport,
                writer: FileControlWriter::WebRtc(writer),
            });
        }
        if !file_status {
            return Err(LuminaFfiError::PeerUpdateRequired);
        }
        if transport.kind() != NativeTransportKind::Quic
            || bound_transport
                .as_ref()
                .is_none_or(|bound| bound.generation() != transport.generation())
        {
            return Err(LuminaFfiError::NotInitialized);
        }
        Ok(Self {
            runtime: runtime.ok_or(LuminaFfiError::NotInitialized)?,
            transport,
            writer: FileControlWriter::Quic(control.ok_or(LuminaFfiError::NotInitialized)?),
        })
    }

    fn chunk_size(&self) -> usize {
        match &self.writer {
            FileControlWriter::Quic(_) => FILE_CHUNK_SIZE,
            #[cfg(feature = "webrtc")]
            FileControlWriter::WebRtc(_) => FILE_CHUNK_SIZE / 2,
        }
    }

    fn send(&self, message: ControlMessage) -> Result<(), LuminaFfiError> {
        if !crate::engine::transport_is_current(&self.transport) {
            return Err(LuminaFfiError::NotInitialized);
        }
        self.runtime.block_on(async {
            let deadline = tokio::time::Instant::now() + crate::engine::CONTROL_SEND_TIMEOUT;
            match &self.writer {
                FileControlWriter::Quic(control) => {
                    let mut writer = tokio::select! {
                        biased;
                        _ = self.transport.cancelled() => return Err(LuminaFfiError::NotInitialized),
                        result = tokio::time::timeout_at(deadline, control.lock()) =>
                            result.map_err(|_| LuminaFfiError::Timeout("File transfer writer is busy.".into()))?,
                    };
                    // The previous owner may have retired while this write was queued.
                    if !crate::engine::transport_is_current(&self.transport) {
                        return Err(LuminaFfiError::NotInitialized);
                    }
                    let result = tokio::time::timeout_at(deadline, writer.send_message(&message)).await;
                    match result {
                        Ok(result) => result.map_err(|_| LuminaFfiError::Transport)?,
                        Err(_) => {
                            // A deadline may interrupt a partially written envelope.
                            // Retire this exact writer, never reuse that partial record.
                            writer.abort_pending_record();
                            return Err(LuminaFfiError::Timeout("File transfer write timed out.".into()));
                        }
                    }
                }
                #[cfg(feature = "webrtc")]
                FileControlWriter::WebRtc(writer) => {
                    tokio::time::timeout_at(deadline, writer.send(&message, &self.transport)).await
                        .map_err(|_| LuminaFfiError::Timeout("File transfer write timed out.".into()))??;
                }
            }
            if !crate::engine::transport_is_current(&self.transport) {
                return Err(LuminaFfiError::NotInitialized);
            }
            Ok(())
        })
    }
}

fn send_upload_file(
    path: &str,
    start: &FileStartPayload,
    chunk_size: usize,
    mut send: impl FnMut(ControlMessage) -> Result<(), LuminaFfiError>,
) -> Result<(), LuminaFfiError> {
    let mut file = File::open(path).map_err(|_| LuminaFfiError::FileTransfer)?;
    send_upload_reader(&mut file, start, chunk_size, send)
}

fn send_upload_reader(
    file: &mut impl Read,
    start: &FileStartPayload,
    chunk_size: usize,
    mut send: impl FnMut(ControlMessage) -> Result<(), LuminaFfiError>,
) -> Result<(), LuminaFfiError> {
    send(ControlMessage::file_start(start))?;
    let mut chunks = FileChunker::new(chunk_size);
    while let Some((offset, eof, bytes)) = chunks
        .next_chunk(file)
        .map_err(|_| LuminaFfiError::FileTransfer)?
    {
        send(ControlMessage::file_chunk(
            &start.transfer_id,
            offset,
            bytes,
            eof,
        ))?;
    }
    Ok(())
}

#[uniffi::export]
pub fn set_incoming_directory(path: String) {
    if let Err(error) = configure_incoming_directory(PathBuf::from(path)) {
        tracing::warn!("failed to set incoming directory: {error}");
    }
}

#[uniffi::export]
pub fn fetch_remote_directory(path: String) -> Result<LuminaRemoteDirListing, LuminaFfiError> {
    // WebRTC sessions keep their control channel in the separate WEBRTC
    // static (ENGINE.control_stream is QUIC/MoQ only), so route through the
    // webrtc-aware path first (mirrors dispatch_control_message).
    #[cfg(feature = "webrtc")]
    if crate::webrtc_transport::is_connected() {
        let listing =
            crate::webrtc_transport::fetch_remote_directory(path).map(to_remote_listing)?;
        return Ok(listing);
    }

    let (runtime, control, response) = {
        let mut state = ENGINE.lock();
        let runtime = state
            .runtime
            .clone()
            .ok_or(LuminaFfiError::NotInitialized)?;
        let control = state
            .control_stream
            .clone()
            .ok_or(LuminaFfiError::NotInitialized)?;
        let (sender, response) = std::sync::mpsc::channel();
        state.pending_directory_response = Some(sender);
        (runtime, control, response)
    };

    if let Err(error) = send_control_message(&runtime, &control, ControlMessage::list_dir(path)) {
        ENGINE.lock().pending_directory_response = None;
        return Err(error);
    }
    let listing = response
        .recv_timeout(std::time::Duration::from_secs(3))
        .map_err(|_| {
            ENGINE.lock().pending_directory_response = None;
            LuminaFfiError::Transport
        })?;
    Ok(to_remote_listing(listing))
}

#[uniffi::export]
pub fn request_remote_file_download(path: String) -> Result<String, LuminaFfiError> {
    // WebRTC sessions keep their control channel in the separate WEBRTC
    // static (ENGINE.control_stream is QUIC/MoQ only), so route through the
    // webrtc-aware path first (mirrors dispatch_control_message).
    #[cfg(feature = "webrtc")]
    if crate::webrtc_transport::is_connected() {
        let transfer_id = {
            let mut state = ENGINE.lock();
            let transfer_id = format!("xfer_{}", state.next_transfer_id);
            state.next_transfer_id += 1;
            transfer_id
        };
        crate::webrtc_transport::send_control(ControlMessage::file_download_request(
            path,
            transfer_id.clone(),
        ))?;
        return Ok(transfer_id);
    }

    let (runtime, control, transfer_id) = {
        let mut state = ENGINE.lock();
        let runtime = state
            .runtime
            .clone()
            .ok_or(LuminaFfiError::NotInitialized)?;
        let control = state
            .control_stream
            .clone()
            .ok_or(LuminaFfiError::NotInitialized)?;
        let transfer_id = format!("xfer_{}", state.next_transfer_id);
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

#[uniffi::export]
pub fn start_file_transfer(path: String, direction: String) -> Result<String, LuminaFfiError> {
    start_file_transfer_to(path, direction, None)
}

#[uniffi::export]
pub fn start_file_transfer_to(
    path: String,
    direction: String,
    remote_path: Option<String>,
) -> Result<String, LuminaFfiError> {
    if !Path::new(&path).is_file() {
        return Err(LuminaFfiError::FileTransfer);
    }

    // WebRTC sessions keep their control channel in the separate WEBRTC
    // static (ENGINE.control_stream is QUIC/MoQ only), so detect the transport
    // up front and route every send through the webrtc-aware path
    // (mirrors dispatch_control_message).
    #[cfg(feature = "webrtc")]
    let over_webrtc = crate::webrtc_transport::is_connected();
    #[cfg(not(feature = "webrtc"))]
    let over_webrtc = false;
    let (runtime, control, transfer_id, file_name, total_bytes) = {
        let mut state = ENGINE.lock();
        let runtime = if over_webrtc {
            None
        } else {
            Some(
                state
                    .runtime
                    .clone()
                    .ok_or(LuminaFfiError::NotInitialized)?,
            )
        };
        let control = if over_webrtc {
            None
        } else {
            Some(
                state
                    .control_stream
                    .clone()
                    .ok_or(LuminaFfiError::NotInitialized)?,
            )
        };
        let transfer_id = format!("xfer_{}", state.next_transfer_id);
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

    // Transport-agnostic send: routes through the WebRTC control channel when
    // connected, otherwise via the QUIC control stream.
    let send_message = move |message: ControlMessage| -> Result<(), LuminaFfiError> {
        #[cfg(feature = "webrtc")]
        if over_webrtc {
            return crate::webrtc_transport::send_control(message);
        }
        match (runtime.as_ref(), control.as_ref()) {
            (Some(runtime), Some(control)) => {
                crate::engine::send_control_message(runtime, control, message)
            }
            _ => Err(LuminaFfiError::NotInitialized),
        }
    };

    let upload_path = path;
    let chunk_transfer_id = transfer_id.clone();
    let file_callback = ENGINE.lock().file_callback.clone();

    thread::spawn(move || {
        let result: Result<(), LuminaFfiError> = (|| {
            let mut file = File::open(&upload_path).map_err(|_| LuminaFfiError::FileTransfer)?;
            let mut buffer = vec![0u8; FILE_CHUNK_SIZE];
            send_message(ControlMessage::file_start(&start))?;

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
                send_message(ControlMessage::file_chunk(
                    &chunk_transfer_id,
                    offset.saturating_sub(chunk_len),
                    chunk,
                    eof,
                ))?;

                if let Some(callback) = file_callback.clone() {
                    callback.on_progress(chunk_transfer_id.clone(), offset, total_bytes);
                }
                if eof {
                    break;
                }
            }
            Ok(())
        })();
        if let Err(error) = result {
            tracing::warn!("background file upload failed: {error}");
        }
    });

    Ok(transfer_id)
}
