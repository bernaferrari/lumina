//! Remote file browser and transfer over the control channel.

use std::fs::File;
use std::io::Read;
use std::path::{Path, PathBuf};
use std::thread;

use lumina_core::control::{ControlMessage, FILE_CHUNK_SIZE, FileStartPayload};
use lumina_core::file_transfer::{
    FileChunker, set_incoming_directory as configure_incoming_directory,
};

use crate::engine::{ENGINE, SessionLease, send_control_message};
use crate::errors::LuminaFfiError;
use crate::transport_registry::{NativeTransportKind, TransportLease};
use crate::types::{LuminaRemoteDirListing, to_remote_listing};
use lumina_transport::quic::ControlSendHalf;
use std::sync::Arc;

#[cfg(test)]
mod tests;

#[derive(Default)]
pub(crate) struct DirectoryReplies {
    pending: Option<(
        u64,
        std::sync::mpsc::Sender<lumina_core::file_browser::DirListPayload>,
    )>,
    legacy_ambiguous: bool,
    pub(crate) parts: lumina_core::file_browser::DirectoryParts,
}

impl DirectoryReplies {
    pub(crate) fn start(
        &mut self,
    ) -> Result<
        (
            u64,
            std::sync::mpsc::Receiver<lumina_core::file_browser::DirListPayload>,
        ),
        LuminaFfiError,
    > {
        use std::sync::atomic::{AtomicU64, Ordering};
        static NEXT_REQUEST: AtomicU64 = AtomicU64::new(1);
        if self.pending.is_some() {
            return Err(LuminaFfiError::Transport);
        }
        let id = NEXT_REQUEST.fetch_add(1, Ordering::Relaxed);
        let (sender, receiver) = std::sync::mpsc::channel();
        self.pending = Some((id, sender));
        self.parts = Default::default();
        Ok((id, receiver))
    }

    pub(crate) fn accepts(&self, id: Option<u64>) -> bool {
        self.pending.as_ref().is_some_and(|(pending, _)| match id {
            Some(id) => id == *pending,
            None => !self.legacy_ambiguous,
        })
    }

    pub(crate) fn cancel(&mut self, id: u64) {
        if self.accepts(Some(id)) {
            self.pending = None;
            self.legacy_ambiguous = true;
            self.parts = Default::default();
        }
    }

    pub(crate) fn take_response(
        &mut self,
        id: Option<u64>,
    ) -> Option<std::sync::mpsc::Sender<lumina_core::file_browser::DirListPayload>> {
        if !self.accepts(id) {
            return None;
        }
        self.parts = Default::default();
        self.pending.take().map(|(_, sender)| sender)
    }
}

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
    let (runtime, control, id, response) = {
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
                let (id, response) = state.directory_replies.start()?;
                Ok::<_, LuminaFfiError>((runtime, control, id, response))
            })
            .ok_or(LuminaFfiError::NotInitialized)??
    };

    if let Err(error) = send_control_message(
        &runtime,
        &control,
        ControlMessage::list_dir_request(path, Some(id)),
    ) {
        let _ = ENGINE.lock().with_session_mut(session, |state| {
            state.directory_replies.cancel(id);
        });
        return Err(error);
    }
    let listing = response
        .recv_timeout(std::time::Duration::from_secs(3))
        .map_err(|_| {
            let _ = ENGINE.lock().with_session_mut(session, |state| {
                state.directory_replies.cancel(id);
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

pub(crate) fn next_id(session: &SessionLease) -> Result<String, LuminaFfiError> {
    use std::sync::atomic::{AtomicU64, Ordering};
    static NEXT: AtomicU64 = AtomicU64::new(1);
    let sequence = NEXT
        .try_update(Ordering::Relaxed, Ordering::Relaxed, |value| {
            value.checked_add(1)
        })
        .map_err(|_| LuminaFfiError::FileTransfer)?;
    Ok(format!("xfer_{}_{}", session.generation(), sequence))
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
    let id = next_id(session)?;
    let task = tasks.admit(
        crate::types::LuminaFileTransfer {
            item_kind: crate::types::LuminaTransferItemKind::File,
            folder_confirmation: None,
            received_folder_token: None,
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
            received_file_token: None,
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
    thread::spawn(move || {
        tasks.wait_terminal(&task);
        if task.timed_out() {
            let _ = sender.send(ControlMessage::file_transfer_cancel(task.id()));
        }
    });
    Ok(id)
}

/// One folder remains one public task, even when it contains thousands of files.
/// Cache is the platform's pre-existing private application directory, never a
/// remote path or a user-selected export destination.
pub(crate) fn request_remote_folder_download_for(
    session: &SessionLease,
    path: String,
    cache_directory: String,
) -> Result<String, LuminaFfiError> {
    #[cfg(unix)]
    {
        start_folder_for(session, path, Some(cache_directory), None)
    }
    #[cfg(not(unix))]
    {
        let _ = (session, path, cache_directory);
        Err(folder_unsupported())
    }
}

pub(crate) fn upload_folder_for(
    session: &SessionLease,
    path: String,
    destination: String,
) -> Result<String, LuminaFfiError> {
    #[cfg(unix)]
    {
        start_folder_for(session, path, None, Some(destination))
    }
    #[cfg(not(unix))]
    {
        let _ = (session, path, destination);
        Err(folder_unsupported())
    }
}

#[cfg(not(unix))]
fn folder_unsupported() -> LuminaFfiError {
    LuminaFfiError::InvalidInput("Folder transfer is unavailable on this platform".into())
}

#[cfg(unix)]
fn start_folder_for(
    session: &SessionLease,
    path: String,
    cache_directory: Option<String>,
    destination: Option<String>,
) -> Result<String, LuminaFfiError> {
    use crate::types::{
        LuminaFileTransfer, LuminaFileTransferDirection as Direction,
        LuminaFileTransferFailure as Failure, LuminaFileTransferState as State,
        LuminaTransferItemKind,
    };
    let sender = Arc::new(FileControlSender::capture(session)?);
    let tasks = ENGINE
        .lock()
        .with_session(session, |state| state.file_tasks.clone())
        .ok_or(LuminaFfiError::NotInitialized)?;
    let upload = destination.is_some();
    let supported = if upload {
        tasks.supports_folder_upload(&sender.transport)
    } else {
        tasks.supports_folder_download(&sender.transport)
    };
    if !supported {
        return Err(LuminaFfiError::InvalidInput(
            "This computer does not support folder transfer".into(),
        ));
    }
    let cache = cache_directory.map(PathBuf::from);
    if !upload && !cache.as_ref().is_some_and(|path| path.is_absolute()) {
        return Err(LuminaFfiError::InvalidInput(
            "Private receive cache is unavailable".into(),
        ));
    }
    let id = next_id(session)?;
    let task = tasks.admit(
        LuminaFileTransfer {
            transfer_id: id.clone(),
            item_kind: LuminaTransferItemKind::Folder,
            folder_confirmation: None,
            bytes_transferred: 0,
            total_bytes: 0,
            state: State::Pending,
            error: None,
            file_name: Path::new(&path)
                .file_name()
                .and_then(|leaf| leaf.to_str())
                .unwrap_or("folder")
                .into(),
            direction: if upload {
                Direction::Upload
            } else {
                Direction::Download
            },
            can_cancel: true,
            received_file_token: None,
            received_folder_token: None,
        },
        sender.transport.clone(),
        true,
    )?;
    let started = match destination {
        Some(destination) => tasks.start_folder_upload(task.clone(), sender, path, destination),
        None => tasks.start_folder_download(
            task.clone(),
            sender,
            path,
            cache.expect("checked private cache path"),
        ),
    };
    if let Err(error) = started {
        tasks.failed(&task, State::Failed, Failure::InvalidResponse);
        tasks.worker_finished(&task);
        return Err(error);
    }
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
    let id = next_id(session)?;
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
            item_kind: crate::types::LuminaTransferItemKind::File,
            folder_confirmation: None,
            received_folder_token: None,
            transfer_id: id.clone(),
            bytes_transferred: 0,
            total_bytes: metadata.len(),
            state: State::Pending,
            error: None,
            file_name,
            direction: Direction::Upload,
            can_cancel: true,
            received_file_token: None,
        },
        sender.transport.clone(),
        true,
    )?;
    #[cfg(test)]
    let test_worker_joins = ENGINE
        .lock()
        .with_session(session, |state| state.test_upload_worker_joins.clone())
        .flatten();
    let _upload_worker = thread::spawn(move || {
        let result = send_upload_reader(&mut source, &start, sender.chunk_size(), |message| {
            if task.cancelled() {
                return Err(LuminaFfiError::FileTransfer);
            }
            if message.kind == lumina_core::control::MSG_FILE_CHUNK {
                let (_, offset, eof, bytes) = message
                    .parse_file_chunk()
                    .map_err(|_| LuminaFfiError::FileTransfer)?;
                tasks.wait_upload_credit(&task, offset, bytes.len(), eof)?;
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
                tasks.failed(&task, State::Failed, failure);
                let _ = sender.send(ControlMessage::file_transfer_cancel(task.id()));
            }
        }
        tasks.worker_finished(&task);
        tasks.wait_terminal(&task);
        if task.timed_out() {
            let _ = sender.send(ControlMessage::file_transfer_cancel(task.id()));
        }
    });
    #[cfg(test)]
    if let Some(joins) = test_worker_joins {
        joins.lock().push(_upload_worker);
    }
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
    if task.is_folder() {
        return Ok(());
    }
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
pub(crate) struct FileControlSender {
    pub(crate) runtime: Arc<tokio::runtime::Runtime>,
    pub(crate) transport: TransportLease,
    writer: FileControlWriter,
}

impl FileControlSender {
    pub(crate) fn capture(session: &SessionLease) -> Result<Self, LuminaFfiError> {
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

    pub(crate) fn chunk_size(&self) -> usize {
        match &self.writer {
            FileControlWriter::Quic(_) => FILE_CHUNK_SIZE,
            #[cfg(feature = "webrtc")]
            FileControlWriter::WebRtc(_) => FILE_CHUNK_SIZE / 2,
        }
    }

    fn send(&self, message: ControlMessage) -> Result<(), LuminaFfiError> {
        self.runtime.block_on(self.send_async(message))
    }
    pub(crate) async fn send_async(&self, message: ControlMessage) -> Result<(), LuminaFfiError> {
        if !crate::engine::transport_is_current(&self.transport) {
            return Err(LuminaFfiError::NotInitialized);
        }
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
                        return Err(LuminaFfiError::Timeout(
                            "File transfer write timed out.".into(),
                        ));
                    }
                }
            }
            #[cfg(feature = "webrtc")]
            FileControlWriter::WebRtc(writer) => {
                tokio::time::timeout_at(deadline, writer.send(&message, &self.transport))
                    .await
                    .map_err(|_| {
                        LuminaFfiError::Timeout("File transfer write timed out.".into())
                    })??;
            }
        }
        if !crate::engine::transport_is_current(&self.transport) {
            return Err(LuminaFfiError::NotInitialized);
        }
        Ok(())
    }
}

#[cfg(test)]
fn send_upload_file(
    path: &str,
    start: &FileStartPayload,
    chunk_size: usize,
    send: impl FnMut(ControlMessage) -> Result<(), LuminaFfiError>,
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

#[cfg(test)]
mod directory_reply_tests {
    use super::*;

    #[test]
    fn late_or_uncorrelated_reply_cannot_complete_the_next_request() {
        let mut replies = DirectoryReplies::default();
        let (old, _) = replies.start().unwrap();
        replies.cancel(old);
        let (current, listing) = replies.start().unwrap();
        assert!(replies.take_response(Some(old)).is_none());
        assert!(replies.take_response(None).is_none());
        replies
            .take_response(Some(current))
            .unwrap()
            .send(lumina_core::file_browser::DirListPayload::unreadable_response())
            .unwrap();
        assert!(listing.try_recv().is_ok());
    }
}
