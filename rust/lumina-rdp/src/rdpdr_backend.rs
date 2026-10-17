//! Local filesystem RDPDR backend for Lumina.

use std::collections::HashMap;
use std::fs::{self, File, OpenOptions};
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};

use ironrdp::rdpdr::backend::RdpdrBackend;
use ironrdp::rdpdr::pdu::efs::{
    Boolean, Characteristics, ClientDriveQueryDirectoryResponse,
    ClientDriveQueryInformationResponse, ClientDriveQueryVolumeInformationResponse,
    ClientDriveSetInformationResponse, CreateDisposition, CreateOptions, DesiredAccess,
    DeviceCloseRequest, DeviceCloseResponse, DeviceControlRequest, DeviceControlResponse,
    DeviceCreateRequest, DeviceCreateResponse, DeviceIoResponse, DeviceReadRequest,
    DeviceReadResponse, DeviceWriteRequest, DeviceWriteResponse, FileAllocationInformation,
    FileAttributes, FileBasicInformation, FileBothDirectoryInformation, FileDirectoryInformation,
    FileDispositionInformation, FileEndOfFileInformation, FileFsAttributeInformation,
    FileFsDeviceInformation, FileFsFullSizeInformation, FileFsSizeInformation,
    FileFsVolumeInformation, FileFullDirectoryInformation, FileInformationClass,
    FileInformationClassLevel, FileNamesInformation, FileRenameInformation,
    FileStandardInformation, FileSystemAttributes, FileSystemInformationClass,
    FileSystemInformationClassLevel, Information, NtStatus, PrinterIoRequest,
    ServerDeviceAnnounceResponse, ServerDriveIoRequest, ServerDriveNotifyChangeDirectoryRequest,
    ServerDriveQueryDirectoryRequest, ServerDriveQueryInformationRequest,
    ServerDriveQueryVolumeInformationRequest, ServerDriveSetInformationRequest,
};
use ironrdp::rdpdr::pdu::esc::{LongReturn, ReturnCode, ScardCall, ScardIoCtlCode};
use ironrdp::rdpdr::pdu::RdpdrPdu;
use ironrdp_core::impl_as_any;
use ironrdp_pdu::{PduErrorExt, PduResult};
use ironrdp_svc::SvcMessage;
use tracing::{debug, warn};

const WINDOWS_EPOCH_OFFSET_SECS: i64 = 11_644_473_600;
const BYTES_PER_SECTOR: u32 = 512;
const SECTORS_PER_ALLOC: u32 = 8;
const BYTES_PER_ALLOC: u64 = 4096;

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
            drives: drives.into_iter().collect(),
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

    fn alloc_file_id(&mut self) -> u32 {
        let id = self.next_file_id;
        self.next_file_id = self.next_file_id.wrapping_add(1).max(1);
        id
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
}

impl LuminaRdpdrBackend {
    fn handle_create(&mut self, req: DeviceCreateRequest) -> PduResult<Vec<SvcMessage>> {
        let device_id = req.device_io_request.device_id;
        let Some(root) = self.drive_root(device_id).map(Path::to_path_buf) else {
            return Ok(Self::respond(RdpdrPdu::DeviceCreateResponse(
                DeviceCreateResponse {
                    device_io_reply: DeviceIoResponse::new(
                        req.device_io_request,
                        NtStatus::UNSUCCESSFUL,
                    ),
                    file_id: 0,
                    information: Information::empty(),
                },
            )));
        };

        let local_path = match resolve_path(&root, &req.path) {
            Ok(path) => path,
            Err(status) => {
                return Ok(Self::respond(RdpdrPdu::DeviceCreateResponse(
                    DeviceCreateResponse {
                        device_io_reply: DeviceIoResponse::new(req.device_io_request, status),
                        file_id: 0,
                        information: Information::empty(),
                    },
                )));
            }
        };

        let wants_directory = req
            .create_options
            .contains(CreateOptions::FILE_DIRECTORY_FILE);
        let exists = local_path.exists();
        let is_directory = exists && local_path.is_dir();

        if wants_directory
            || (!req
                .create_options
                .contains(CreateOptions::FILE_NON_DIRECTORY_FILE)
                && is_directory)
        {
            return self.handle_create_directory(req, local_path, exists);
        }

        self.handle_create_file(req, local_path, exists)
    }

    fn handle_create_directory(
        &mut self,
        req: DeviceCreateRequest,
        local_path: PathBuf,
        exists: bool,
    ) -> PduResult<Vec<SvcMessage>> {
        let (status, information) = match req.create_disposition {
            CreateDisposition::FILE_OPEN
            | CreateDisposition::FILE_OPEN_IF
            | CreateDisposition::FILE_OVERWRITE
            | CreateDisposition::FILE_OVERWRITE_IF => {
                if !exists {
                    if req.create_disposition == CreateDisposition::FILE_OPEN {
                        return Ok(Self::respond(RdpdrPdu::DeviceCreateResponse(
                            DeviceCreateResponse {
                                device_io_reply: DeviceIoResponse::new(
                                    req.device_io_request,
                                    NtStatus::NO_SUCH_FILE,
                                ),
                                file_id: 0,
                                information: Information::empty(),
                            },
                        )));
                    }
                    if let Err(error) = fs::create_dir_all(&local_path) {
                        return Ok(Self::respond(RdpdrPdu::DeviceCreateResponse(
                            DeviceCreateResponse {
                                device_io_reply: DeviceIoResponse::new(
                                    req.device_io_request,
                                    Self::io_error_status(error),
                                ),
                                file_id: 0,
                                information: Information::empty(),
                            },
                        )));
                    }
                    (NtStatus::SUCCESS, Information::FILE_SUPERSEDED)
                } else if !local_path.is_dir() {
                    return Ok(Self::respond(RdpdrPdu::DeviceCreateResponse(
                        DeviceCreateResponse {
                            device_io_reply: DeviceIoResponse::new(
                                req.device_io_request,
                                NtStatus::NOT_A_DIRECTORY,
                            ),
                            file_id: 0,
                            information: Information::empty(),
                        },
                    )));
                } else {
                    (NtStatus::SUCCESS, Information::FILE_OPENED)
                }
            }
            CreateDisposition::FILE_CREATE => {
                if exists {
                    return Ok(Self::respond(RdpdrPdu::DeviceCreateResponse(
                        DeviceCreateResponse {
                            device_io_reply: DeviceIoResponse::new(
                                req.device_io_request,
                                NtStatus::OBJECT_NAME_COLLISION,
                            ),
                            file_id: 0,
                            information: Information::empty(),
                        },
                    )));
                }
                if let Err(error) = fs::create_dir_all(&local_path) {
                    return Ok(Self::respond(RdpdrPdu::DeviceCreateResponse(
                        DeviceCreateResponse {
                            device_io_reply: DeviceIoResponse::new(
                                req.device_io_request,
                                Self::io_error_status(error),
                            ),
                            file_id: 0,
                            information: Information::empty(),
                        },
                    )));
                }
                (NtStatus::SUCCESS, Information::FILE_SUPERSEDED)
            }
            CreateDisposition::FILE_SUPERSEDE => {
                if let Err(error) = fs::create_dir_all(&local_path) {
                    return Ok(Self::respond(RdpdrPdu::DeviceCreateResponse(
                        DeviceCreateResponse {
                            device_io_reply: DeviceIoResponse::new(
                                req.device_io_request,
                                Self::io_error_status(error),
                            ),
                            file_id: 0,
                            information: Information::empty(),
                        },
                    )));
                }
                (NtStatus::SUCCESS, Information::FILE_SUPERSEDED)
            }
            _ => (NtStatus::NOT_SUPPORTED, Information::empty()),
        };

        if status != NtStatus::SUCCESS {
            return Ok(Self::respond(RdpdrPdu::DeviceCreateResponse(
                DeviceCreateResponse {
                    device_io_reply: DeviceIoResponse::new(req.device_io_request, status),
                    file_id: 0,
                    information: Information::empty(),
                },
            )));
        }

        let file_id = self.alloc_file_id();
        self.handles.insert(
            file_id,
            OpenHandle::Directory {
                path: local_path,
                enumerator: None,
            },
        );

        Ok(Self::respond(RdpdrPdu::DeviceCreateResponse(
            DeviceCreateResponse {
                device_io_reply: DeviceIoResponse::new(req.device_io_request, NtStatus::SUCCESS),
                file_id,
                information,
            },
        )))
    }

    fn handle_create_file(
        &mut self,
        req: DeviceCreateRequest,
        local_path: PathBuf,
        exists: bool,
    ) -> PduResult<Vec<SvcMessage>> {
        let mut options = OpenOptions::new();
        let read = req
            .desired_access
            .contains(DesiredAccess::FILE_READ_DATA_OR_FILE_LIST_DIRECTORY)
            || req.desired_access.contains(DesiredAccess::GENERIC_READ);
        let write = req
            .desired_access
            .contains(DesiredAccess::FILE_WRITE_DATA_OR_FILE_ADD_FILE)
            || req.desired_access.contains(DesiredAccess::GENERIC_WRITE);

        if read {
            options.read(true);
        }
        if write {
            options.write(true);
        }
        if !read && !write {
            options.read(true);
        }

        let (create_new, truncate) = match req.create_disposition {
            CreateDisposition::FILE_SUPERSEDE => (true, true),
            CreateDisposition::FILE_OPEN => (false, false),
            CreateDisposition::FILE_CREATE => (true, false),
            CreateDisposition::FILE_OPEN_IF => (!exists, false),
            CreateDisposition::FILE_OVERWRITE => (false, true),
            CreateDisposition::FILE_OVERWRITE_IF => (false, true),
            _ => {
                return Ok(Self::respond(RdpdrPdu::DeviceCreateResponse(
                    DeviceCreateResponse {
                        device_io_reply: DeviceIoResponse::new(
                            req.device_io_request,
                            NtStatus::NOT_SUPPORTED,
                        ),
                        file_id: 0,
                        information: Information::empty(),
                    },
                )));
            }
        };

        if create_new {
            options.create(true);
        }
        if truncate {
            options.truncate(true);
        }

        if req.create_disposition == CreateDisposition::FILE_OPEN && !exists {
            return Ok(Self::respond(RdpdrPdu::DeviceCreateResponse(
                DeviceCreateResponse {
                    device_io_reply: DeviceIoResponse::new(
                        req.device_io_request,
                        NtStatus::NO_SUCH_FILE,
                    ),
                    file_id: 0,
                    information: Information::empty(),
                },
            )));
        }

        if req.create_disposition == CreateDisposition::FILE_CREATE && exists {
            return Ok(Self::respond(RdpdrPdu::DeviceCreateResponse(
                DeviceCreateResponse {
                    device_io_reply: DeviceIoResponse::new(
                        req.device_io_request,
                        NtStatus::OBJECT_NAME_COLLISION,
                    ),
                    file_id: 0,
                    information: Information::empty(),
                },
            )));
        }

        if write && !exists {
            if let Some(parent) = local_path.parent() {
                let _ = fs::create_dir_all(parent);
            }
        }

        let file = match options.open(&local_path) {
            Ok(file) => file,
            Err(error) => {
                return Ok(Self::respond(RdpdrPdu::DeviceCreateResponse(
                    DeviceCreateResponse {
                        device_io_reply: DeviceIoResponse::new(
                            req.device_io_request,
                            Self::io_error_status(error),
                        ),
                        file_id: 0,
                        information: Information::empty(),
                    },
                )));
            }
        };

        let information = match req.create_disposition {
            CreateDisposition::FILE_SUPERSEDE
            | CreateDisposition::FILE_CREATE
            | CreateDisposition::FILE_OVERWRITE
            | CreateDisposition::FILE_OVERWRITE_IF
                if !exists
                    || matches!(
                        req.create_disposition,
                        CreateDisposition::FILE_SUPERSEDE
                            | CreateDisposition::FILE_OVERWRITE
                            | CreateDisposition::FILE_OVERWRITE_IF
                    ) =>
            {
                Information::FILE_SUPERSEDED
            }
            _ => Information::FILE_OPENED,
        };

        let file_id = self.alloc_file_id();
        self.handles.insert(
            file_id,
            OpenHandle::File {
                file,
                path: local_path,
            },
        );

        Ok(Self::respond(RdpdrPdu::DeviceCreateResponse(
            DeviceCreateResponse {
                device_io_reply: DeviceIoResponse::new(req.device_io_request, NtStatus::SUCCESS),
                file_id,
                information,
            },
        )))
    }

    fn handle_close(&mut self, req: DeviceCloseRequest) -> PduResult<Vec<SvcMessage>> {
        self.handles.remove(&req.device_io_request.file_id);
        Ok(Self::respond(RdpdrPdu::DeviceCloseResponse(
            DeviceCloseResponse {
                device_io_response: DeviceIoResponse::new(req.device_io_request, NtStatus::SUCCESS),
            },
        )))
    }

    fn handle_read(&mut self, req: DeviceReadRequest) -> PduResult<Vec<SvcMessage>> {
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

    fn handle_set_information(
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
                if *delete_pending != 0 {
                    if let Some(path) = self.handles.get(&file_id).and_then(handle_path).cloned() {
                        let _ = fs::remove_file(&path);
                    }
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

    fn handle_write(&mut self, req: DeviceWriteRequest) -> PduResult<Vec<SvcMessage>> {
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

    fn handle_query_directory(
        &mut self,
        req: ServerDriveQueryDirectoryRequest,
    ) -> PduResult<Vec<SvcMessage>> {
        let file_id = req.device_io_request.file_id;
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
            let entries = match build_dir_entries(&dir_path, &req.path) {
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

    fn handle_query_information(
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

    fn handle_query_volume_information(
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

    fn unsupported_io(
        device_io_request: ironrdp::rdpdr::pdu::efs::DeviceIoRequest,
    ) -> PduResult<Vec<SvcMessage>> {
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

fn handle_path(handle: &OpenHandle) -> Option<&PathBuf> {
    match handle {
        OpenHandle::File { path, .. } | OpenHandle::Directory { path, .. } => Some(path),
    }
}

fn resolve_path(root: &Path, rdp_path: &str) -> Result<PathBuf, NtStatus> {
    let root = root.canonicalize().unwrap_or_else(|_| root.to_path_buf());
    let trimmed = rdp_path.trim_start_matches('\\');
    let mut local = root.clone();

    if !trimmed.is_empty() {
        for part in trimmed.split('\\') {
            if part.is_empty() || part == "." {
                continue;
            }
            if part == ".." {
                return Err(NtStatus::ACCESS_DENIED);
            }
            local.push(part);
        }
    }

    if local.exists() {
        let canonical = local.canonicalize().map_err(|_| NtStatus::UNSUCCESSFUL)?;
        if !canonical.starts_with(&root) {
            return Err(NtStatus::ACCESS_DENIED);
        }
        return Ok(canonical);
    }

    // The final component(s) may not exist yet (create path). Canonicalize the
    // deepest EXISTING ancestor so a symlinked parent cannot smuggle the new
    // path outside the share: `~/LuminaShare/link -> /etc` + create
    // `link/x` must resolve against /etc, fail the root check, and be denied.
    let mut ancestor = local.as_path();
    let mut suffix = PathBuf::new();
    while !ancestor.exists() {
        let parent = match ancestor.parent() {
            Some(parent) => parent,
            None => return Err(NtStatus::ACCESS_DENIED),
        };
        suffix = ancestor
            .file_name()
            .map(PathBuf::from)
            .unwrap_or_default()
            .join(&suffix);
        ancestor = parent;
        if ancestor == root {
            break;
        }
    }
    let canonical_ancestor = ancestor
        .canonicalize()
        .map_err(|_| NtStatus::UNSUCCESSFUL)?;
    if !canonical_ancestor.starts_with(&root) {
        return Err(NtStatus::ACCESS_DENIED);
    }

    Ok(local)
}

/// True when [path] resolves inside the current share root.
fn share_root_contains(path: &Path) -> bool {
    match path.canonicalize() {
        Ok(canonical) => {
            let root = crate::share::share_root();
            canonical.starts_with(root.canonicalize().unwrap_or(root))
        }
        // Not-yet-existing path: lexical check only; resolve_path re-checks on use.
        Err(_) => path.starts_with(crate::share::share_root()),
    }
}

fn build_dir_entries(dir_path: &Path, pattern: &str) -> Result<Vec<DirEntry>, NtStatus> {
    let mut entries = Vec::new();

    entries.push(DirEntry {
        name: ".".to_owned(),
        path: dir_path.to_path_buf(),
    });

    // `..` only when it stays inside the share: at the root itself the parent
    // would point outside the share and advertise an out-of-root path.
    if let Some(parent) = dir_path.parent() {
        if parent != dir_path && share_root_contains(parent) {
            entries.push(DirEntry {
                name: "..".to_owned(),
                path: parent.to_path_buf(),
            });
        }
    }

    let read_dir = fs::read_dir(dir_path).map_err(LuminaRdpdrBackend::io_error_status)?;
    let mut names = Vec::new();
    for entry in read_dir {
        let entry = entry.map_err(LuminaRdpdrBackend::io_error_status)?;
        let file_name = entry.file_name().to_string_lossy().into_owned();
        if matches_pattern(&file_name, pattern) {
            names.push((file_name, entry.path()));
        }
    }
    names.sort_by_key(|(name, _)| name.to_lowercase());

    for (name, path) in names {
        entries.push(DirEntry { name, path });
    }

    Ok(entries)
}

fn matches_pattern(name: &str, pattern: &str) -> bool {
    let pattern = pattern.trim_start_matches('\\');
    if pattern.is_empty() || pattern == "*" || pattern == "*.*" {
        return true;
    }
    if let Some(suffix) = pattern.strip_prefix("*.") {
        return name
            .rsplit('.')
            .next()
            .is_some_and(|ext| ext.eq_ignore_ascii_case(suffix));
    }
    if let Some(prefix) = pattern.strip_suffix('*') {
        return name.starts_with(prefix);
    }
    name.eq_ignore_ascii_case(pattern)
}

fn directory_info_from_entry(
    name: &str,
    metadata: Option<&fs::Metadata>,
    class: FileInformationClassLevel,
) -> Option<FileInformationClass> {
    let (creation, accessed, modified, size, attributes) = if let Some(metadata) = metadata {
        (
            system_time_to_filetime(metadata.created().ok()),
            system_time_to_filetime(metadata.accessed().ok()),
            system_time_to_filetime(metadata.modified().ok()),
            metadata.len() as i64,
            file_attributes_from_metadata(metadata),
        )
    } else {
        (0, 0, 0, 0, FileAttributes::FILE_ATTRIBUTE_DIRECTORY)
    };

    match class {
        FileInformationClassLevel::FILE_BOTH_DIRECTORY_INFORMATION => Some(
            FileInformationClass::BothDirectory(FileBothDirectoryInformation::new(
                creation,
                accessed,
                modified,
                modified,
                size,
                attributes,
                name.to_owned(),
            )),
        ),
        FileInformationClassLevel::FILE_FULL_DIRECTORY_INFORMATION => Some(
            FileInformationClass::FullDirectory(FileFullDirectoryInformation::new(
                creation,
                accessed,
                modified,
                modified,
                size,
                attributes,
                name.to_owned(),
            )),
        ),
        FileInformationClassLevel::FILE_DIRECTORY_INFORMATION => Some(
            FileInformationClass::Directory(FileDirectoryInformation::new(
                creation,
                accessed,
                modified,
                modified,
                size,
                attributes,
                name.to_owned(),
            )),
        ),
        FileInformationClassLevel::FILE_NAMES_INFORMATION => Some(FileInformationClass::Names(
            FileNamesInformation::new(name.to_owned()),
        )),
        _ => None,
    }
}

fn file_attributes_from_metadata(metadata: &fs::Metadata) -> FileAttributes {
    let mut attrs = if metadata.is_dir() {
        FileAttributes::FILE_ATTRIBUTE_DIRECTORY
    } else {
        FileAttributes::FILE_ATTRIBUTE_NORMAL
    };
    if metadata.permissions().readonly() {
        attrs |= FileAttributes::FILE_ATTRIBUTE_READONLY;
    }
    attrs
}

fn system_time_to_filetime(time: Option<SystemTime>) -> i64 {
    let duration = time
        .and_then(|time| time.duration_since(UNIX_EPOCH).ok())
        .unwrap_or_default();
    let secs = duration.as_secs() as i64;
    let nanos = duration.subsec_nanos() as i64;
    (secs + WINDOWS_EPOCH_OFFSET_SECS) * 10_000_000 + nanos / 100
}

fn disk_space_bytes(_path: &Path) -> Option<(u64, u64)> {
    None
}
