//! RDPDR query handlers for directories, file metadata, and volume metadata.

use std::fs;

use ironrdp::rdpdr::pdu::RdpdrPdu;
use ironrdp::rdpdr::pdu::efs::{
    Boolean, Characteristics, ClientDriveQueryDirectoryResponse,
    ClientDriveQueryInformationResponse, ClientDriveQueryVolumeInformationResponse,
    DeviceIoResponse, FileBasicInformation, FileFsAttributeInformation, FileFsDeviceInformation,
    FileFsFullSizeInformation, FileFsSizeInformation, FileFsVolumeInformation,
    FileInformationClass, FileInformationClassLevel, FileStandardInformation, FileSystemAttributes,
    FileSystemInformationClass, FileSystemInformationClassLevel, NtStatus,
    ServerDriveQueryDirectoryRequest, ServerDriveQueryInformationRequest,
    ServerDriveQueryVolumeInformationRequest,
};
use ironrdp_pdu::PduResult;
use ironrdp_svc::SvcMessage;

use super::metadata::{
    BYTES_PER_ALLOC, BYTES_PER_SECTOR, SECTORS_PER_ALLOC, directory_info_from_entry,
    disk_space_bytes, file_attributes_from_metadata, system_time_to_filetime,
};
use super::path::build_dir_entries;
use super::{DirEnumerator, LuminaRdpdrBackend, OpenHandle, handle_path};

impl LuminaRdpdrBackend {
    pub(super) fn handle_query_directory(
        &mut self,
        req: ServerDriveQueryDirectoryRequest,
    ) -> PduResult<Vec<SvcMessage>> {
        let file_id = req.device_io_request.file_id;
        let root = self
            .drive_root(req.device_io_request.device_id)
            .map(std::path::Path::to_path_buf);
        let Some(OpenHandle::Directory { path, enumerator }) = self.handles.get_mut(&file_id)
        else {
            return Ok(Self::respond(RdpdrPdu::ClientDriveQueryDirectoryResponse(
                ClientDriveQueryDirectoryResponse {
                    device_io_reply: DeviceIoResponse::new(
                        req.device_io_request,
                        NtStatus::NOT_A_DIRECTORY,
                    ),
                    buffer: None,
                },
            )));
        };

        if req.initial_query != 0 {
            let dir_path = path.clone();
            let Some(root) = root else {
                return Ok(Self::respond(RdpdrPdu::ClientDriveQueryDirectoryResponse(
                    ClientDriveQueryDirectoryResponse {
                        device_io_reply: DeviceIoResponse::new(
                            req.device_io_request,
                            NtStatus::UNSUCCESSFUL,
                        ),
                        buffer: None,
                    },
                )));
            };
            let entries = match build_dir_entries(&dir_path, &req.path, &root) {
                Ok(entries) => entries,
                Err(status) => {
                    return Ok(Self::respond(RdpdrPdu::ClientDriveQueryDirectoryResponse(
                        ClientDriveQueryDirectoryResponse {
                            device_io_reply: DeviceIoResponse::new(req.device_io_request, status),
                            buffer: None,
                        },
                    )));
                }
            };
            *enumerator = Some(DirEnumerator { entries, index: 0 });
        }

        let Some(enumerator) = enumerator else {
            return Ok(Self::respond(RdpdrPdu::ClientDriveQueryDirectoryResponse(
                ClientDriveQueryDirectoryResponse {
                    device_io_reply: DeviceIoResponse::new(
                        req.device_io_request,
                        NtStatus::NO_MORE_FILES,
                    ),
                    buffer: None,
                },
            )));
        };

        if enumerator.index >= enumerator.entries.len() {
            return Ok(Self::respond(RdpdrPdu::ClientDriveQueryDirectoryResponse(
                ClientDriveQueryDirectoryResponse {
                    device_io_reply: DeviceIoResponse::new(
                        req.device_io_request,
                        NtStatus::NO_MORE_FILES,
                    ),
                    buffer: None,
                },
            )));
        }

        let entry = &enumerator.entries[enumerator.index];
        enumerator.index += 1;

        let metadata = fs::metadata(&entry.path).ok();
        let buffer =
            directory_info_from_entry(&entry.name, metadata.as_ref(), req.file_info_class_lvl);

        Ok(Self::respond(RdpdrPdu::ClientDriveQueryDirectoryResponse(
            ClientDriveQueryDirectoryResponse {
                device_io_reply: DeviceIoResponse::new(req.device_io_request, NtStatus::SUCCESS),
                buffer,
            },
        )))
    }

    pub(super) fn handle_query_information(
        &mut self,
        req: ServerDriveQueryInformationRequest,
    ) -> PduResult<Vec<SvcMessage>> {
        let path = self
            .handles
            .get(&req.device_io_request.file_id)
            .and_then(handle_path)
            .cloned();

        let Some(path) = path else {
            return Ok(Self::respond(
                RdpdrPdu::ClientDriveQueryInformationResponse(
                    ClientDriveQueryInformationResponse {
                        device_io_response: DeviceIoResponse::new(
                            req.device_io_request,
                            NtStatus::UNSUCCESSFUL,
                        ),
                        buffer: None,
                    },
                ),
            ));
        };

        let metadata = match fs::metadata(&path) {
            Ok(metadata) => metadata,
            Err(error) => {
                return Ok(Self::respond(
                    RdpdrPdu::ClientDriveQueryInformationResponse(
                        ClientDriveQueryInformationResponse {
                            device_io_response: DeviceIoResponse::new(
                                req.device_io_request,
                                Self::io_error_status(error),
                            ),
                            buffer: None,
                        },
                    ),
                ));
            }
        };

        let buffer = match req.file_info_class_lvl {
            FileInformationClassLevel::FILE_BASIC_INFORMATION => {
                Some(FileInformationClass::Basic(FileBasicInformation {
                    creation_time: system_time_to_filetime(metadata.created().ok()),
                    last_access_time: system_time_to_filetime(metadata.accessed().ok()),
                    last_write_time: system_time_to_filetime(metadata.modified().ok()),
                    change_time: system_time_to_filetime(metadata.modified().ok()),
                    file_attributes: file_attributes_from_metadata(&metadata),
                }))
            }
            FileInformationClassLevel::FILE_STANDARD_INFORMATION => {
                Some(FileInformationClass::Standard(FileStandardInformation {
                    allocation_size: metadata.len() as i64,
                    end_of_file: metadata.len() as i64,
                    number_of_links: 1,
                    delete_pending: Boolean::False,
                    directory: if metadata.is_dir() {
                        Boolean::True
                    } else {
                        Boolean::False
                    },
                }))
            }
            _ => None,
        };

        let status = if buffer.is_some() {
            NtStatus::SUCCESS
        } else {
            NtStatus::NOT_SUPPORTED
        };

        Ok(Self::respond(
            RdpdrPdu::ClientDriveQueryInformationResponse(ClientDriveQueryInformationResponse {
                device_io_response: DeviceIoResponse::new(req.device_io_request, status),
                buffer,
            }),
        ))
    }

    pub(super) fn handle_query_volume_information(
        &mut self,
        req: ServerDriveQueryVolumeInformationRequest,
    ) -> PduResult<Vec<SvcMessage>> {
        let device_id = req.device_io_request.device_id;
        let root = self.drive_root(device_id);

        let (total_bytes, free_bytes) = root
            .and_then(disk_space_bytes)
            .unwrap_or((100 * 1024 * 1024 * 1024, 50 * 1024 * 1024 * 1024));

        let total_alloc = (total_bytes / BYTES_PER_ALLOC) as i64;
        let free_alloc = (free_bytes / BYTES_PER_ALLOC) as i64;

        let buffer = match req.fs_info_class_lvl {
            FileSystemInformationClassLevel::FILE_FS_VOLUME_INFORMATION => {
                Some(FileSystemInformationClass::FileFsVolumeInformation(
                    FileFsVolumeInformation {
                        volume_creation_time: 0,
                        volume_serial_number: 0x4C75_6D69, // "Lumi"-ish
                        supports_objects: Boolean::False,
                        volume_label: "Lumina".to_owned(),
                    },
                ))
            }
            FileSystemInformationClassLevel::FILE_FS_SIZE_INFORMATION => Some(
                FileSystemInformationClass::FileFsSizeInformation(FileFsSizeInformation {
                    total_alloc_units: total_alloc,
                    available_alloc_units: free_alloc,
                    sectors_per_alloc_unit: SECTORS_PER_ALLOC,
                    bytes_per_sector: BYTES_PER_SECTOR,
                }),
            ),
            FileSystemInformationClassLevel::FILE_FS_FULL_SIZE_INFORMATION => Some(
                FileSystemInformationClass::FileFsFullSizeInformation(FileFsFullSizeInformation {
                    total_alloc_units: total_alloc,
                    caller_available_alloc_units: free_alloc,
                    actual_available_alloc_units: free_alloc,
                    sectors_per_alloc_unit: SECTORS_PER_ALLOC,
                    bytes_per_sector: BYTES_PER_SECTOR,
                }),
            ),
            FileSystemInformationClassLevel::FILE_FS_ATTRIBUTE_INFORMATION => {
                Some(FileSystemInformationClass::FileFsAttributeInformation(
                    FileFsAttributeInformation {
                        file_system_attributes: FileSystemAttributes::FILE_CASE_PRESERVED_NAMES
                            | FileSystemAttributes::FILE_CASE_SENSITIVE_SEARCH
                            | FileSystemAttributes::FILE_UNICODE_ON_DISK
                            | FileSystemAttributes::FILE_PERSISTENT_ACLS,
                        max_component_name_len: 255,
                        file_system_name: "LUMINA".to_owned(),
                    },
                ))
            }
            FileSystemInformationClassLevel::FILE_FS_DEVICE_INFORMATION => {
                Some(FileSystemInformationClass::FileFsDeviceInformation(
                    FileFsDeviceInformation {
                        device_type: 0x0000_0007, // FILE_DEVICE_DISK
                        characteristics: Characteristics::FILE_REMOTE_DEVICE,
                    },
                ))
            }
            _ => None,
        };

        let status = if buffer.is_some() {
            NtStatus::SUCCESS
        } else {
            NtStatus::NOT_SUPPORTED
        };

        Ok(Self::respond(
            RdpdrPdu::ClientDriveQueryVolumeInformationResponse(
                ClientDriveQueryVolumeInformationResponse::new(
                    req.device_io_request,
                    status,
                    buffer,
                ),
            ),
        ))
    }
}
