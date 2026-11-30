//! Local filesystem RDPDR backend for Lumina.

mod create;
mod io;
mod metadata;
mod path;
mod query;
#[cfg(test)]
mod tests;

use std::collections::HashMap;
use std::fs::File;
use std::path::{Path, PathBuf};

use ironrdp::rdpdr::backend::RdpdrBackend;
use ironrdp::rdpdr::pdu::RdpdrPdu;
use ironrdp::rdpdr::pdu::efs::{
    DeviceCloseResponse, DeviceControlRequest, DeviceControlResponse, DeviceIoRequest,
    DeviceIoResponse, NtStatus, PrinterIoRequest, ServerDeviceAnnounceResponse,
    ServerDriveIoRequest, ServerDriveNotifyChangeDirectoryRequest,
};
use ironrdp::rdpdr::pdu::esc::{LongReturn, ReturnCode, ScardCall, ScardIoCtlCode};
use ironrdp_core::impl_as_any;
use ironrdp_pdu::PduResult;
use ironrdp_svc::SvcMessage;
use tracing::{debug, warn};

const MAX_OPEN_HANDLES: usize = 512;

#[derive(Debug)]
struct DirEntry {
    name: String,
    path: PathBuf,
}

#[derive(Debug)]
struct DirEnumerator {
    entries: Vec<DirEntry>,
    index: usize,
}

#[derive(Debug)]
enum OpenHandle {
    File {
        file: File,
        path: PathBuf,
    },
    Directory {
        path: PathBuf,
        enumerator: Option<DirEnumerator>,
    },
}

#[derive(Debug)]
pub struct LuminaRdpdrBackend {
    drives: HashMap<u32, PathBuf>,
    handles: HashMap<u32, OpenHandle>,
    next_file_id: u32,
    pending_scard_messages: Vec<SvcMessage>,
}

impl LuminaRdpdrBackend {
    pub fn new(drives: Vec<(u32, PathBuf)>) -> Self {
        Self {
            drives: drives
                .into_iter()
                .map(|(id, root)| {
                    let canonical = root.canonicalize().unwrap_or(root);
                    (id, canonical)
                })
                .collect(),
            handles: HashMap::new(),
            next_file_id: 1,
            pending_scard_messages: Vec::new(),
        }
    }

    pub fn take_pending_scard_messages(&mut self) -> Vec<SvcMessage> {
        std::mem::take(&mut self.pending_scard_messages)
    }

    fn drive_root(&self, device_id: u32) -> Option<&Path> {
        self.drives.get(&device_id).map(PathBuf::as_path)
    }

    fn alloc_file_id(&mut self) -> Option<u32> {
        if self.handles.len() >= MAX_OPEN_HANDLES {
            return None;
        }
        let mut id = self.next_file_id;
        while id == 0 || self.handles.contains_key(&id) {
            id = id.wrapping_add(1);
        }
        self.next_file_id = id.wrapping_add(1);
        Some(id)
    }

    fn respond(pdu: RdpdrPdu) -> Vec<SvcMessage> {
        vec![SvcMessage::from(pdu)]
    }

    fn io_error_status(error: std::io::Error) -> NtStatus {
        match error.kind() {
            std::io::ErrorKind::NotFound => NtStatus::NO_SUCH_FILE,
            std::io::ErrorKind::PermissionDenied => NtStatus::ACCESS_DENIED,
            std::io::ErrorKind::AlreadyExists => NtStatus::OBJECT_NAME_COLLISION,
            _ => NtStatus::UNSUCCESSFUL,
        }
    }

    fn unsupported_io(device_io_request: DeviceIoRequest) -> PduResult<Vec<SvcMessage>> {
        Ok(Self::respond(RdpdrPdu::DeviceCloseResponse(
            DeviceCloseResponse {
                device_io_response: DeviceIoResponse::new(
                    device_io_request,
                    NtStatus::NOT_SUPPORTED,
                ),
            },
        )))
    }
}

fn handle_path(handle: &OpenHandle) -> Option<&PathBuf> {
    match handle {
        OpenHandle::File { path, .. } | OpenHandle::Directory { path, .. } => Some(path),
    }
}

impl_as_any!(LuminaRdpdrBackend);

impl RdpdrBackend for LuminaRdpdrBackend {
    fn handle_server_device_announce_response(
        &mut self,
        pdu: ServerDeviceAnnounceResponse,
    ) -> PduResult<()> {
        debug!(device_id = pdu.device_id, result = ?pdu.result_code, "RDPDR device announce response");
        Ok(())
    }

    fn handle_scard_call(
        &mut self,
        req: DeviceControlRequest<ScardIoCtlCode>,
        _call: ScardCall,
    ) -> PduResult<()> {
        // A smart-card call can carry PIN-verify APDUs; never log its contents.
        warn!("RDPDR smartcard redirection not supported");
        let output = LongReturn::new(ReturnCode::UnsupportedFeature);
        let response = DeviceControlResponse::new(req, NtStatus::SUCCESS, Some(Box::new(output)));
        self.pending_scard_messages
            .push(SvcMessage::from(RdpdrPdu::DeviceControlResponse(response)));
        Ok(())
    }

    fn handle_printer_io_request(&mut self, req: PrinterIoRequest) -> PduResult<Vec<SvcMessage>> {
        // Printer requests can carry print-job bytes; log only that one arrived.
        warn!("RDPDR printer redirection not supported");
        let device_io_request = req.into_device_io_request();
        Ok(vec![SvcMessage::from(RdpdrPdu::DeviceCloseResponse(
            DeviceCloseResponse {
                device_io_response: DeviceIoResponse::new(
                    device_io_request,
                    NtStatus::NOT_SUPPORTED,
                ),
            },
        ))])
    }

    fn handle_drive_io_request(&mut self, req: ServerDriveIoRequest) -> PduResult<Vec<SvcMessage>> {
        match req {
            ServerDriveIoRequest::ServerCreateDriveRequest(req) => self.handle_create(req),
            ServerDriveIoRequest::DeviceCloseRequest(req) => self.handle_close(req),
            ServerDriveIoRequest::DeviceReadRequest(req) => self.handle_read(req),
            ServerDriveIoRequest::ServerDriveQueryDirectoryRequest(req) => {
                self.handle_query_directory(req)
            }
            ServerDriveIoRequest::ServerDriveQueryInformationRequest(req) => {
                self.handle_query_information(req)
            }
            ServerDriveIoRequest::ServerDriveQueryVolumeInformationRequest(req) => {
                self.handle_query_volume_information(req)
            }
            ServerDriveIoRequest::DeviceWriteRequest(req) => self.handle_write(req),
            ServerDriveIoRequest::ServerDriveSetInformationRequest(req) => {
                self.handle_set_information(req)
            }
            ServerDriveIoRequest::ServerDriveLockControlRequest(req) => {
                Self::unsupported_io(req.device_io_request)
            }
            ServerDriveIoRequest::DeviceControlRequest(req) => Self::unsupported_io(req.header),
            ServerDriveIoRequest::ServerDriveNotifyChangeDirectoryRequest(
                ServerDriveNotifyChangeDirectoryRequest {
                    device_io_request, ..
                },
            ) => Self::unsupported_io(device_io_request),
        }
    }
}
