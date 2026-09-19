//! Remote file browser and transfer over the control channel.

use std::fs::{self, File};
use std::io::Read;
use std::path::{Path, PathBuf};
use std::thread;

use lumina_core::control::{ControlMessage, FileStartPayload, FILE_CHUNK_SIZE};
use lumina_core::file_transfer::set_incoming_directory as configure_incoming_directory;

use crate::engine::{send_control_message, SessionLease, ENGINE};
use crate::errors::LuminaFfiError;
use crate::types::{to_remote_listing, LuminaRemoteDirListing};

/// Fetch a directory through one captured direct-QUIC session. The pending
/// response is stored on that session rather than on the active compatibility
/// facade, so another viewer cannot consume or clear it.
pub(crate) fn fetch_remote_directory_for(
    session: &SessionLease,
    path: String,
) -> Result<LuminaRemoteDirListing, LuminaFfiError> {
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

pub(crate) fn request_remote_file_download_for(
    session: &SessionLease,
    path: String,
) -> Result<String, LuminaFfiError> {
    let (runtime, control, transfer_id) = {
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
                let transfer_id = format!("xfer_{}", state.next_transfer_id);
                state.next_transfer_id += 1;
                Ok::<_, LuminaFfiError>((runtime, control, transfer_id))
            })
            .ok_or(LuminaFfiError::NotInitialized)??
    };
    send_control_message(
        &runtime,
        &control,
        ControlMessage::file_download_request(path, transfer_id.clone()),
    )?;
    Ok(transfer_id)
}

pub(crate) fn start_file_transfer_for(
    session: &SessionLease,
    path: String,
    direction: String,
    remote_path: Option<String>,
) -> Result<String, LuminaFfiError> {
    if !Path::new(&path).is_file() {
        return Err(LuminaFfiError::FileTransfer);
    }
    let (runtime, control, transfer_id, file_name, total_bytes, file_callback) = {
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
                Ok::<_, LuminaFfiError>((
                    runtime,
                    control,
                    transfer_id,
                    file_name,
                    total_bytes,
                    state.file_callback.clone(),
                ))
            })
            .ok_or(LuminaFfiError::NotInitialized)??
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
    let owner = session.clone();
    thread::spawn(move || {
        let result: Result<(), LuminaFfiError> = (|| {
            let mut file = File::open(&upload_path).map_err(|_| LuminaFfiError::FileTransfer)?;
            let mut buffer = vec![0u8; FILE_CHUNK_SIZE];
            let send_owned = |message: ControlMessage| {
                if !ENGINE.lock().owns_session(&owner) {
                    return Err(LuminaFfiError::NotInitialized);
                }
                send_control_message(&runtime, &control, message)
            };
            send_owned(ControlMessage::file_start(&start))?;
            let mut offset = 0u64;
            loop {
                let read_len = file
                    .read(&mut buffer)
                    .map_err(|_| LuminaFfiError::FileTransfer)?;
                if read_len == 0 {
                    break;
                }
                let chunk_len = u64::try_from(read_len).unwrap_or(u64::MAX);
                offset = offset.saturating_add(chunk_len);
                let eof = offset >= total_bytes;
                send_owned(ControlMessage::file_chunk(
                    &chunk_transfer_id,
                    offset.saturating_sub(chunk_len),
                    &buffer[..read_len],
                    eof,
                ))?;
                if ENGINE.lock().owns_session(&owner) {
                    if let Some(callback) = file_callback.as_ref() {
                        callback.on_progress(chunk_transfer_id.clone(), offset, total_bytes);
                    }
                }
                if eof {
                    break;
                }
            }
            Ok(())
        })();
        if let Err(error) = result {
            tracing::warn!("background session-owned file upload failed: {error}");
        }
    });
    Ok(transfer_id)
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
