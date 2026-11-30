//! RDPDR file and directory open/create handlers.

use std::fs::{self, OpenOptions};
use std::path::{Path, PathBuf};

use ironrdp::rdpdr::pdu::RdpdrPdu;
use ironrdp::rdpdr::pdu::efs::{
    CreateDisposition, CreateOptions, DesiredAccess, DeviceCreateRequest, DeviceCreateResponse,
    DeviceIoResponse, Information, NtStatus,
};
use ironrdp_pdu::PduResult;
use ironrdp_svc::SvcMessage;

use super::path::resolve_path;
use super::{LuminaRdpdrBackend, MAX_OPEN_HANDLES, OpenHandle};

impl LuminaRdpdrBackend {
    pub(super) fn handle_create(&mut self, req: DeviceCreateRequest) -> PduResult<Vec<SvcMessage>> {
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

        if self.handles.len() >= MAX_OPEN_HANDLES {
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
        }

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

        self.handle_create_file(req, local_path, exists, &root)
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

        let Some(file_id) = self.alloc_file_id() else {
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
        root: &Path,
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

        let (create, create_new, truncate) = match req.create_disposition {
            CreateDisposition::FILE_SUPERSEDE => (true, false, true),
            CreateDisposition::FILE_OPEN => (false, false, false),
            CreateDisposition::FILE_CREATE => (false, true, false),
            CreateDisposition::FILE_OPEN_IF => (!exists, false, false),
            CreateDisposition::FILE_OVERWRITE => (false, false, true),
            CreateDisposition::FILE_OVERWRITE_IF => (true, false, true),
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

        if create {
            options.create(true);
        }
        if create_new {
            options.create_new(true);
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

        if write
            && (create || create_new)
            && !exists
            && let Some(parent) = local_path.parent()
        {
            if !parent.starts_with(root) {
                return Ok(Self::respond(RdpdrPdu::DeviceCreateResponse(
                    DeviceCreateResponse {
                        device_io_reply: DeviceIoResponse::new(
                            req.device_io_request,
                            NtStatus::ACCESS_DENIED,
                        ),
                        file_id: 0,
                        information: Information::empty(),
                    },
                )));
            }
            if let Err(error) = fs::create_dir_all(parent) {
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

        let information = if req.create_disposition == CreateDisposition::FILE_SUPERSEDE || !exists
        {
            Information::FILE_SUPERSEDED
        } else if matches!(
            req.create_disposition,
            CreateDisposition::FILE_OVERWRITE | CreateDisposition::FILE_OVERWRITE_IF
        ) {
            Information::FILE_OVERWRITTEN
        } else {
            Information::FILE_OPENED
        };

        let Some(file_id) = self.alloc_file_id() else {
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
}
