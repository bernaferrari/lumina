//! RDPDR file read, write, close, resize, delete, and rename handlers.

use std::fs;
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::Path;

use ironrdp::rdpdr::pdu::RdpdrPdu;
use ironrdp::rdpdr::pdu::efs::{
    Boolean, ClientDriveSetInformationResponse, DeviceCloseRequest, DeviceCloseResponse,
    DeviceIoResponse, DeviceReadRequest, DeviceReadResponse, DeviceWriteRequest,
    DeviceWriteResponse, FileAllocationInformation, FileDispositionInformation,
    FileEndOfFileInformation, FileInformationClass, FileRenameInformation, NtStatus,
    ServerDriveSetInformationRequest,
};
use ironrdp_pdu::{PduErrorExt, PduResult};
use ironrdp_svc::SvcMessage;

use super::path::resolve_path;
use super::{LuminaRdpdrBackend, OpenHandle, handle_path};

impl LuminaRdpdrBackend {
    pub(super) fn handle_close(&mut self, req: DeviceCloseRequest) -> PduResult<Vec<SvcMessage>> {
        self.handles.remove(&req.device_io_request.file_id);
        Ok(Self::respond(RdpdrPdu::DeviceCloseResponse(
            DeviceCloseResponse {
                device_io_response: DeviceIoResponse::new(req.device_io_request, NtStatus::SUCCESS),
            },
        )))
    }

    pub(super) fn handle_read(&mut self, req: DeviceReadRequest) -> PduResult<Vec<SvcMessage>> {
        let Some(OpenHandle::File { file, .. }) =
            self.handles.get_mut(&req.device_io_request.file_id)
        else {
            return Ok(Self::respond(RdpdrPdu::DeviceReadResponse(
                DeviceReadResponse {
                    device_io_reply: DeviceIoResponse::new(
                        req.device_io_request,
                        NtStatus::UNSUCCESSFUL,
                    ),
                    read_data: Vec::new(),
                },
            )));
        };

        if file.seek(SeekFrom::Start(req.offset)).is_err() {
            return Ok(Self::respond(RdpdrPdu::DeviceReadResponse(
                DeviceReadResponse {
                    device_io_reply: DeviceIoResponse::new(
                        req.device_io_request,
                        NtStatus::UNSUCCESSFUL,
                    ),
                    read_data: Vec::new(),
                },
            )));
        }

        let mut buffer = vec![0u8; req.length as usize];
        let read_len = match file.read(&mut buffer) {
            Ok(0) => 0,
            Ok(n) => n,
            Err(_) => {
                return Ok(Self::respond(RdpdrPdu::DeviceReadResponse(
                    DeviceReadResponse {
                        device_io_reply: DeviceIoResponse::new(
                            req.device_io_request,
                            NtStatus::UNSUCCESSFUL,
                        ),
                        read_data: Vec::new(),
                    },
                )));
            }
        };
        buffer.truncate(read_len);

        Ok(Self::respond(RdpdrPdu::DeviceReadResponse(
            DeviceReadResponse {
                device_io_reply: DeviceIoResponse::new(req.device_io_request, NtStatus::SUCCESS),
                read_data: buffer,
            },
        )))
    }

    pub(super) fn handle_set_information(
        &mut self,
        req: ServerDriveSetInformationRequest,
    ) -> PduResult<Vec<SvcMessage>> {
        let file_id = req.device_io_request.file_id;
        let status = match &req.set_buffer {
            FileInformationClass::EndOfFile(FileEndOfFileInformation { end_of_file }) => {
                self.apply_file_len(file_id, *end_of_file)
            }
            FileInformationClass::Allocation(FileAllocationInformation { allocation_size }) => {
                self.apply_file_len(file_id, *allocation_size)
            }
            FileInformationClass::Disposition(FileDispositionInformation { delete_pending }) => {
                if *delete_pending != 0
                    && let Some(path) = self.handles.get(&file_id).and_then(handle_path).cloned()
                {
                    let _ = fs::remove_file(&path);
                }
                NtStatus::SUCCESS
            }
            FileInformationClass::Rename(rename) => self.apply_rename(file_id, rename),
            FileInformationClass::Basic(_) => NtStatus::SUCCESS,
            _ => NtStatus::NOT_SUPPORTED,
        };

        let response = ClientDriveSetInformationResponse::new(&req, status).map_err(|error| {
            ironrdp_pdu::PduError::encode("ClientDriveSetInformationResponse", error)
        })?;
        Ok(Self::respond(RdpdrPdu::ClientDriveSetInformationResponse(
            response,
        )))
    }

    fn apply_file_len(&mut self, file_id: u32, len: i64) -> NtStatus {
        if len < 0 {
            return NtStatus::UNSUCCESSFUL;
        }
        let Some(OpenHandle::File { file, .. }) = self.handles.get_mut(&file_id) else {
            return NtStatus::UNSUCCESSFUL;
        };
        match file.set_len(len as u64) {
            Ok(()) => NtStatus::SUCCESS,
            Err(_) => NtStatus::UNSUCCESSFUL,
        }
    }

    fn apply_rename(&mut self, file_id: u32, rename: &FileRenameInformation) -> NtStatus {
        let old_path = match self.handles.get(&file_id).and_then(handle_path) {
            Some(path) => path.clone(),
            None => return NtStatus::UNSUCCESSFUL,
        };
        let device_id = self
            .drives
            .iter()
            .find_map(|(id, root)| old_path.starts_with(root).then_some(*id));
        let Some(device_id) = device_id else {
            return NtStatus::UNSUCCESSFUL;
        };
        let Some(root) = self.drive_root(device_id).map(Path::to_path_buf) else {
            return NtStatus::UNSUCCESSFUL;
        };
        let new_path = match resolve_path(&root, &rename.file_name) {
            Ok(path) => path,
            Err(status) => return status,
        };
        if new_path.exists() && rename.replace_if_exists != Boolean::True {
            return NtStatus::OBJECT_NAME_COLLISION;
        }
        if let Some(parent) = new_path.parent() {
            let _ = fs::create_dir_all(parent);
        }
        match fs::rename(&old_path, &new_path) {
            Ok(()) => {
                if let Some(handle) = self.handles.get_mut(&file_id) {
                    match handle {
                        OpenHandle::File { path, .. } | OpenHandle::Directory { path, .. } => {
                            *path = new_path;
                        }
                    }
                }
                NtStatus::SUCCESS
            }
            Err(_) => NtStatus::UNSUCCESSFUL,
        }
    }

    pub(super) fn handle_write(&mut self, req: DeviceWriteRequest) -> PduResult<Vec<SvcMessage>> {
        let write_len = req.write_data.len() as u32;
        let Some(OpenHandle::File { file, .. }) =
            self.handles.get_mut(&req.device_io_request.file_id)
        else {
            return Ok(Self::respond(RdpdrPdu::DeviceWriteResponse(
                DeviceWriteResponse {
                    device_io_reply: DeviceIoResponse::new(
                        req.device_io_request,
                        NtStatus::UNSUCCESSFUL,
                    ),
                    length: 0,
                },
            )));
        };

        if file.seek(SeekFrom::Start(req.offset)).is_err() {
            return Ok(Self::respond(RdpdrPdu::DeviceWriteResponse(
                DeviceWriteResponse {
                    device_io_reply: DeviceIoResponse::new(
                        req.device_io_request,
                        NtStatus::UNSUCCESSFUL,
                    ),
                    length: 0,
                },
            )));
        }

        match file.write_all(&req.write_data) {
            Ok(()) => Ok(Self::respond(RdpdrPdu::DeviceWriteResponse(
                DeviceWriteResponse {
                    device_io_reply: DeviceIoResponse::new(
                        req.device_io_request,
                        NtStatus::SUCCESS,
                    ),
                    length: write_len,
                },
            ))),
            Err(error) => Ok(Self::respond(RdpdrPdu::DeviceWriteResponse(
                DeviceWriteResponse {
                    device_io_reply: DeviceIoResponse::new(
                        req.device_io_request,
                        Self::io_error_status(error),
                    ),
                    length: 0,
                },
            ))),
        }
    }
}
