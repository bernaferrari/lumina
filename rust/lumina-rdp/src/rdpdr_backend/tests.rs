use std::fs;
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{Duration, UNIX_EPOCH};

use ironrdp::rdpdr::backend::RdpdrBackend;
use ironrdp::rdpdr::pdu::efs::{
    Boolean, CreateDisposition, CreateOptions, DesiredAccess, DeviceCloseRequest,
    DeviceCreateRequest, DeviceIoRequest, DeviceReadRequest, DeviceWriteRequest,
    FileAllocationInformation, FileAttributes, FileBasicInformation, FileDispositionInformation,
    FileEndOfFileInformation, FileInformationClass, FileInformationClassLevel,
    FileRenameInformation, FileSystemInformationClassLevel, Information, MajorFunction,
    MinorFunction, NtStatus, ServerDriveIoRequest, ServerDriveQueryDirectoryRequest,
    ServerDriveQueryInformationRequest, ServerDriveQueryVolumeInformationRequest,
    ServerDriveSetInformationRequest, SharedAccess,
};
use ironrdp_svc::SvcMessage;

use super::metadata::{
    WINDOWS_EPOCH_OFFSET_SECS, directory_info_from_entry, file_attributes_from_metadata,
    system_time_to_filetime,
};
use super::path::{matches_pattern, resolve_path};
use super::{LuminaRdpdrBackend, OpenHandle};

static NEXT_DIR_SEQ: AtomicU64 = AtomicU64::new(0);

struct TempDrive {
    root: PathBuf,
}

impl TempDrive {
    fn new(label: &str) -> Self {
        let seq = NEXT_DIR_SEQ.fetch_add(1, Ordering::Relaxed);
        let root = std::env::temp_dir().join(format!(
            "lumina-rdpdr-test-{label}-{}-{seq}",
            std::process::id()
        ));
        fs::create_dir_all(&root).expect("create temp drive root");
        Self {
            root: root.canonicalize().unwrap_or(root),
        }
    }
}

impl Drop for TempDrive {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.root);
    }
}

fn io_req(device_id: u32, file_id: u32, completion_id: u32) -> DeviceIoRequest {
    DeviceIoRequest {
        device_id,
        file_id,
        completion_id,
        major_function: MajorFunction::Create,
        minor_function: MinorFunction::from(0),
    }
}

fn decode_io_status(messages: &[SvcMessage]) -> (u32, u32, NtStatus, Vec<u8>) {
    assert_eq!(messages.len(), 1);
    let wire = messages[0]
        .encode_unframed_pdu()
        .expect("encode SvcMessage");
    assert!(
        wire.len() >= 16,
        "RDPDR IO response too short: {}",
        wire.len()
    );
    // 4-byte SharedHeader followed by DeviceIoResponse (device_id, completion_id, io_status).
    let device_id = u32::from_le_bytes(wire[4..8].try_into().unwrap());
    let completion_id = u32::from_le_bytes(wire[8..12].try_into().unwrap());
    let status = NtStatus::from(u32::from_le_bytes(wire[12..16].try_into().unwrap()));
    (device_id, completion_id, status, wire[16..].to_vec())
}

fn create_req(
    device_id: u32,
    path: &str,
    desired_access: DesiredAccess,
    create_disposition: CreateDisposition,
    create_options: CreateOptions,
) -> ServerDriveIoRequest {
    ServerDriveIoRequest::ServerCreateDriveRequest(DeviceCreateRequest {
        device_io_request: io_req(device_id, 0, 1),
        desired_access,
        allocation_size: 0,
        file_attributes: FileAttributes::FILE_ATTRIBUTE_NORMAL,
        shared_access: SharedAccess::empty(),
        create_disposition,
        create_options,
        path: path.to_owned(),
    })
}

#[test]
fn resolve_path_handles_windows_separators_and_denies_traversal() {
    let drive = TempDrive::new("resolve");
    fs::create_dir_all(drive.root.join("sub")).unwrap();
    fs::write(drive.root.join("sub/file.txt"), b"ok").unwrap();

    assert_eq!(resolve_path(&drive.root, "").unwrap(), drive.root);
    assert_eq!(resolve_path(&drive.root, "\\").unwrap(), drive.root);
    assert_eq!(
        resolve_path(&drive.root, "\\.\\sub\\.\\file.txt").unwrap(),
        drive.root.join("sub/file.txt")
    );
    assert_eq!(
        resolve_path(&drive.root, "\\sub\\new_file.txt").unwrap(),
        drive.root.join("sub/new_file.txt")
    );

    assert_eq!(
        resolve_path(&drive.root, "\\..").unwrap_err(),
        NtStatus::ACCESS_DENIED
    );
    assert_eq!(
        resolve_path(&drive.root, "\\sub\\..\\..\\etc\\passwd").unwrap_err(),
        NtStatus::ACCESS_DENIED
    );
}

#[cfg(unix)]
#[test]
fn resolve_path_denies_symlink_escape_for_existing_and_new_files() {
    let drive = TempDrive::new("symlink");
    let outside = TempDrive::new("outside");
    let outside_file = outside.root.join("secret.txt");
    fs::write(&outside_file, b"secret").unwrap();

    let file_link = drive.root.join("escaped-file.txt");
    std::os::unix::fs::symlink(&outside_file, &file_link).unwrap();
    assert_eq!(
        resolve_path(&drive.root, "\\escaped-file.txt").unwrap_err(),
        NtStatus::ACCESS_DENIED
    );

    let dir_link = drive.root.join("escaped-dir");
    std::os::unix::fs::symlink(&outside.root, &dir_link).unwrap();
    // Existing target inside symlinked directory
    assert_eq!(
        resolve_path(&drive.root, "\\escaped-dir\\secret.txt").unwrap_err(),
        NtStatus::ACCESS_DENIED
    );
    // Not-yet-existing create target under symlinked directory
    assert_eq!(
        resolve_path(&drive.root, "\\escaped-dir\\brand-new.txt").unwrap_err(),
        NtStatus::ACCESS_DENIED
    );
}

#[test]
fn wildcard_pattern_matching_covers_empty_star_ext_prefix_and_exact() {
    assert!(matches_pattern("report.txt", ""));
    assert!(matches_pattern("report.txt", "*"));
    assert!(matches_pattern("report.txt", "*.*"));
    assert!(matches_pattern("report.txt", "\\*"));
    assert!(matches_pattern("Report.TXT", "*.txt"));
    assert!(!matches_pattern("report.md", "*.txt"));
    assert!(matches_pattern("lumina_log.bin", "lumina*"));
    assert!(!matches_pattern("other_log.bin", "lumina*"));
    assert!(matches_pattern("README.md", "\\readme.md"));
    assert!(!matches_pattern("README.txt", "readme.md"));
}

#[test]
fn filetime_and_metadata_conversion_match_windows_conventions() {
    let epoch_ft = system_time_to_filetime(Some(UNIX_EPOCH));
    assert_eq!(epoch_ft, WINDOWS_EPOCH_OFFSET_SECS * 10_000_000);
    assert_eq!(system_time_to_filetime(None), epoch_ft);

    let plus_one_sec = UNIX_EPOCH + Duration::new(1, 500);
    assert_eq!(
        system_time_to_filetime(Some(plus_one_sec)),
        (WINDOWS_EPOCH_OFFSET_SECS + 1) * 10_000_000 + 5
    );

    let drive = TempDrive::new("meta");
    let file_path = drive.root.join("doc.txt");
    fs::write(&file_path, b"hello").unwrap();
    let dir_meta = fs::metadata(&drive.root).unwrap();
    let file_meta = fs::metadata(&file_path).unwrap();
    assert!(
        file_attributes_from_metadata(&dir_meta).contains(FileAttributes::FILE_ATTRIBUTE_DIRECTORY)
    );
    assert!(
        file_attributes_from_metadata(&file_meta).contains(FileAttributes::FILE_ATTRIBUTE_NORMAL)
    );

    for class in [
        FileInformationClassLevel::FILE_BOTH_DIRECTORY_INFORMATION,
        FileInformationClassLevel::FILE_FULL_DIRECTORY_INFORMATION,
        FileInformationClassLevel::FILE_DIRECTORY_INFORMATION,
        FileInformationClassLevel::FILE_NAMES_INFORMATION,
    ] {
        assert!(directory_info_from_entry("doc.txt", Some(&file_meta), class).is_some());
    }
    assert!(
        directory_info_from_entry(
            "doc.txt",
            Some(&file_meta),
            FileInformationClassLevel::FILE_BASIC_INFORMATION,
        )
        .is_none()
    );
}

#[test]
fn drive_create_write_read_resize_rename_delete_and_close_flow() {
    let drive = TempDrive::new("rw");
    let mut backend = LuminaRdpdrBackend::new(vec![(1, drive.root.clone())]);

    // Unknown device id fails cleanly.
    let resp = backend
        .handle_drive_io_request(create_req(
            99,
            "\\a.txt",
            DesiredAccess::GENERIC_READ,
            CreateDisposition::FILE_OPEN,
            CreateOptions::empty(),
        ))
        .unwrap();
    assert_eq!(decode_io_status(&resp).2, NtStatus::UNSUCCESSFUL);

    // Traversal rejected with ACCESS_DENIED.
    let resp = backend
        .handle_drive_io_request(create_req(
            1,
            "\\..\\escape.txt",
            DesiredAccess::GENERIC_READ,
            CreateDisposition::FILE_OPEN,
            CreateOptions::empty(),
        ))
        .unwrap();
    assert_eq!(decode_io_status(&resp).2, NtStatus::ACCESS_DENIED);

    // FILE_OPEN on missing file returns NO_SUCH_FILE.
    let resp = backend
        .handle_drive_io_request(create_req(
            1,
            "\\missing.txt",
            DesiredAccess::GENERIC_READ,
            CreateDisposition::FILE_OPEN,
            CreateOptions::empty(),
        ))
        .unwrap();
    assert_eq!(decode_io_status(&resp).2, NtStatus::NO_SUCH_FILE);

    // FILE_CREATE creates file and returns handle.
    let resp = backend
        .handle_drive_io_request(create_req(
            1,
            "\\nested\\hello.txt",
            DesiredAccess::GENERIC_READ | DesiredAccess::GENERIC_WRITE,
            CreateDisposition::FILE_CREATE,
            CreateOptions::FILE_NON_DIRECTORY_FILE,
        ))
        .unwrap();
    let (_, _, status, body) = decode_io_status(&resp);
    assert_eq!(status, NtStatus::SUCCESS);
    let file_id = u32::from_le_bytes(body[0..4].try_into().unwrap());
    assert!(file_id >= 1);

    // Second FILE_CREATE on same path returns OBJECT_NAME_COLLISION.
    let resp = backend
        .handle_drive_io_request(create_req(
            1,
            "\\nested\\hello.txt",
            DesiredAccess::GENERIC_WRITE,
            CreateDisposition::FILE_CREATE,
            CreateOptions::FILE_NON_DIRECTORY_FILE,
        ))
        .unwrap();
    assert_eq!(decode_io_status(&resp).2, NtStatus::OBJECT_NAME_COLLISION);

    // Write payload at offset 0 and patch at offset 6.
    let write_resp = backend
        .handle_drive_io_request(ServerDriveIoRequest::DeviceWriteRequest(
            DeviceWriteRequest {
                device_io_request: io_req(1, file_id, 2),
                offset: 0,
                write_data: b"hello world!".to_vec(),
            },
        ))
        .unwrap();
    let (_, _, status, body) = decode_io_status(&write_resp);
    assert_eq!(status, NtStatus::SUCCESS);
    assert_eq!(u32::from_le_bytes(body[0..4].try_into().unwrap()), 12);

    // Read back from offset 6.
    let read_resp = backend
        .handle_drive_io_request(ServerDriveIoRequest::DeviceReadRequest(DeviceReadRequest {
            device_io_request: io_req(1, file_id, 3),
            length: 16,
            offset: 6,
        }))
        .unwrap();
    let (_, _, status, body) = decode_io_status(&read_resp);
    assert_eq!(status, NtStatus::SUCCESS);
    let read_len = u32::from_le_bytes(body[0..4].try_into().unwrap()) as usize;
    assert_eq!(&body[4..4 + read_len], b"world!");

    // Set EndOfFile to 5 bytes (truncates file).
    let trunc_resp = backend
        .handle_drive_io_request(ServerDriveIoRequest::ServerDriveSetInformationRequest(
            ServerDriveSetInformationRequest {
                device_io_request: io_req(1, file_id, 4),
                set_buffer: FileInformationClass::EndOfFile(FileEndOfFileInformation {
                    end_of_file: 5,
                }),
            },
        ))
        .unwrap();
    assert_eq!(decode_io_status(&trunc_resp).2, NtStatus::SUCCESS);
    assert_eq!(
        fs::read(drive.root.join("nested/hello.txt")).unwrap(),
        b"hello"
    );

    // Negative EndOfFile / Allocation rejected.
    let neg_resp = backend
        .handle_drive_io_request(ServerDriveIoRequest::ServerDriveSetInformationRequest(
            ServerDriveSetInformationRequest {
                device_io_request: io_req(1, file_id, 5),
                set_buffer: FileInformationClass::Allocation(FileAllocationInformation {
                    allocation_size: -1,
                }),
            },
        ))
        .unwrap();
    assert_eq!(decode_io_status(&neg_resp).2, NtStatus::UNSUCCESSFUL);

    // Rename inside drive succeeds and updates handle path; escape rename denied.
    let escape_rename = backend
        .handle_drive_io_request(ServerDriveIoRequest::ServerDriveSetInformationRequest(
            ServerDriveSetInformationRequest {
                device_io_request: io_req(1, file_id, 6),
                set_buffer: FileInformationClass::Rename(FileRenameInformation {
                    replace_if_exists: Boolean::False,
                    file_name: "\\..\\escaped.txt".into(),
                }),
            },
        ))
        .unwrap();
    assert_eq!(decode_io_status(&escape_rename).2, NtStatus::ACCESS_DENIED);

    let ok_rename = backend
        .handle_drive_io_request(ServerDriveIoRequest::ServerDriveSetInformationRequest(
            ServerDriveSetInformationRequest {
                device_io_request: io_req(1, file_id, 7),
                set_buffer: FileInformationClass::Rename(FileRenameInformation {
                    replace_if_exists: Boolean::False,
                    file_name: "\\nested\\renamed.txt".into(),
                }),
            },
        ))
        .unwrap();
    assert_eq!(decode_io_status(&ok_rename).2, NtStatus::SUCCESS);
    assert!(drive.root.join("nested/renamed.txt").exists());

    // Rename collision when replace_if_exists == False.
    fs::write(drive.root.join("nested/existing.txt"), b"keep").unwrap();
    let collide_rename = backend
        .handle_drive_io_request(ServerDriveIoRequest::ServerDriveSetInformationRequest(
            ServerDriveSetInformationRequest {
                device_io_request: io_req(1, file_id, 8),
                set_buffer: FileInformationClass::Rename(FileRenameInformation {
                    replace_if_exists: Boolean::False,
                    file_name: "\\nested\\existing.txt".into(),
                }),
            },
        ))
        .unwrap();
    assert_eq!(
        decode_io_status(&collide_rename).2,
        NtStatus::OBJECT_NAME_COLLISION
    );

    // Set Basic info succeeds, then Disposition delete_pending removes the file.
    let basic_resp = backend
        .handle_drive_io_request(ServerDriveIoRequest::ServerDriveSetInformationRequest(
            ServerDriveSetInformationRequest {
                device_io_request: io_req(1, file_id, 9),
                set_buffer: FileInformationClass::Basic(FileBasicInformation {
                    creation_time: 0,
                    last_access_time: 0,
                    last_write_time: 0,
                    change_time: 0,
                    file_attributes: FileAttributes::FILE_ATTRIBUTE_NORMAL,
                }),
            },
        ))
        .unwrap();
    assert_eq!(decode_io_status(&basic_resp).2, NtStatus::SUCCESS);

    let del_resp = backend
        .handle_drive_io_request(ServerDriveIoRequest::ServerDriveSetInformationRequest(
            ServerDriveSetInformationRequest {
                device_io_request: io_req(1, file_id, 10),
                set_buffer: FileInformationClass::Disposition(FileDispositionInformation {
                    delete_pending: 1,
                }),
            },
        ))
        .unwrap();
    assert_eq!(decode_io_status(&del_resp).2, NtStatus::SUCCESS);
    assert!(!drive.root.join("nested/renamed.txt").exists());

    // Close removes handle so subsequent reads fail.
    let close_resp = backend
        .handle_drive_io_request(ServerDriveIoRequest::DeviceCloseRequest(
            DeviceCloseRequest {
                device_io_request: io_req(1, file_id, 11),
            },
        ))
        .unwrap();
    assert_eq!(decode_io_status(&close_resp).2, NtStatus::SUCCESS);

    let read_after_close = backend
        .handle_drive_io_request(ServerDriveIoRequest::DeviceReadRequest(DeviceReadRequest {
            device_io_request: io_req(1, file_id, 12),
            length: 4,
            offset: 0,
        }))
        .unwrap();
    assert_eq!(
        decode_io_status(&read_after_close).2,
        NtStatus::UNSUCCESSFUL
    );
}

#[test]
fn directory_create_query_and_volume_information_handlers() {
    let drive = TempDrive::new("dir");
    fs::write(drive.root.join("alpha.txt"), b"a").unwrap();
    fs::write(drive.root.join("beta.md"), b"bb").unwrap();
    let mut backend = LuminaRdpdrBackend::new(vec![(1, drive.root.clone())]);

    // Opening a regular file as a directory returns NOT_A_DIRECTORY.
    let bad_dir = backend
        .handle_drive_io_request(create_req(
            1,
            "\\alpha.txt",
            DesiredAccess::GENERIC_READ,
            CreateDisposition::FILE_OPEN,
            CreateOptions::FILE_DIRECTORY_FILE,
        ))
        .unwrap();
    assert_eq!(decode_io_status(&bad_dir).2, NtStatus::NOT_A_DIRECTORY);

    // Create a subdirectory via FILE_CREATE, then reject duplicate.
    let mk_dir = backend
        .handle_drive_io_request(create_req(
            1,
            "\\sub",
            DesiredAccess::GENERIC_READ,
            CreateDisposition::FILE_CREATE,
            CreateOptions::FILE_DIRECTORY_FILE,
        ))
        .unwrap();
    assert_eq!(decode_io_status(&mk_dir).2, NtStatus::SUCCESS);
    assert!(drive.root.join("sub").is_dir());

    let dup_dir = backend
        .handle_drive_io_request(create_req(
            1,
            "\\sub",
            DesiredAccess::GENERIC_READ,
            CreateDisposition::FILE_CREATE,
            CreateOptions::FILE_DIRECTORY_FILE,
        ))
        .unwrap();
    assert_eq!(
        decode_io_status(&dup_dir).2,
        NtStatus::OBJECT_NAME_COLLISION
    );

    // Open drive root and enumerate `*.txt` entries until NO_MORE_FILES.
    let open_root = backend
        .handle_drive_io_request(create_req(
            1,
            "\\",
            DesiredAccess::GENERIC_READ,
            CreateDisposition::FILE_OPEN,
            CreateOptions::FILE_DIRECTORY_FILE,
        ))
        .unwrap();
    let (_, _, status, body) = decode_io_status(&open_root);
    assert_eq!(status, NtStatus::SUCCESS);
    let dir_id = u32::from_le_bytes(body[0..4].try_into().unwrap());
    assert!(matches!(
        backend.handles.get(&dir_id),
        Some(OpenHandle::Directory { .. })
    ));

    let mut statuses = Vec::new();
    for step in 0..5 {
        let resp = backend
            .handle_drive_io_request(ServerDriveIoRequest::ServerDriveQueryDirectoryRequest(
                ServerDriveQueryDirectoryRequest {
                    device_io_request: io_req(1, dir_id, 20 + step),
                    file_info_class_lvl: FileInformationClassLevel::FILE_NAMES_INFORMATION,
                    initial_query: u8::from(step == 0),
                    path: "*.txt".into(),
                },
            ))
            .unwrap();
        let status = decode_io_status(&resp).2;
        statuses.push(status);
        if status == NtStatus::NO_MORE_FILES {
            break;
        }
    }
    // At least `.` and `alpha.txt`, then NO_MORE_FILES.
    assert!(statuses.len() >= 3);
    assert_eq!(*statuses.last().unwrap(), NtStatus::NO_MORE_FILES);

    // Query information on the directory handle (Basic, Standard, unsupported).
    for (class, expected) in [
        (
            FileInformationClassLevel::FILE_BASIC_INFORMATION,
            NtStatus::SUCCESS,
        ),
        (
            FileInformationClassLevel::FILE_STANDARD_INFORMATION,
            NtStatus::SUCCESS,
        ),
        (
            FileInformationClassLevel::FILE_NAMES_INFORMATION,
            NtStatus::NOT_SUPPORTED,
        ),
    ] {
        let resp = backend
            .handle_drive_io_request(ServerDriveIoRequest::ServerDriveQueryInformationRequest(
                ServerDriveQueryInformationRequest {
                    device_io_request: io_req(1, dir_id, 30),
                    file_info_class_lvl: class,
                },
            ))
            .unwrap();
        assert_eq!(decode_io_status(&resp).2, expected);
    }

    // Query volume information across all 5 supported FS classes + unsupported class.
    for (class, expected) in [
        (
            FileSystemInformationClassLevel::FILE_FS_VOLUME_INFORMATION,
            NtStatus::SUCCESS,
        ),
        (
            FileSystemInformationClassLevel::FILE_FS_SIZE_INFORMATION,
            NtStatus::SUCCESS,
        ),
        (
            FileSystemInformationClassLevel::FILE_FS_FULL_SIZE_INFORMATION,
            NtStatus::SUCCESS,
        ),
        (
            FileSystemInformationClassLevel::FILE_FS_ATTRIBUTE_INFORMATION,
            NtStatus::SUCCESS,
        ),
        (
            FileSystemInformationClassLevel::FILE_FS_DEVICE_INFORMATION,
            NtStatus::SUCCESS,
        ),
        (
            FileSystemInformationClassLevel::from(0xFFFF),
            NtStatus::NOT_SUPPORTED,
        ),
    ] {
        let resp = backend
            .handle_drive_io_request(
                ServerDriveIoRequest::ServerDriveQueryVolumeInformationRequest(
                    ServerDriveQueryVolumeInformationRequest {
                        device_io_request: io_req(1, dir_id, 40),
                        fs_info_class_lvl: class,
                    },
                ),
            )
            .unwrap();
        assert_eq!(decode_io_status(&resp).2, expected);
    }
}

#[test]
fn unsupported_scard_and_query_on_non_directory_return_expected_statuses() {
    let drive = TempDrive::new("misc");
    let mut backend = LuminaRdpdrBackend::new(vec![(1, drive.root.clone())]);

    // Querying directory on invalid/file handle returns NOT_A_DIRECTORY.
    let resp = backend
        .handle_drive_io_request(ServerDriveIoRequest::ServerDriveQueryDirectoryRequest(
            ServerDriveQueryDirectoryRequest {
                device_io_request: io_req(1, 999, 1),
                file_info_class_lvl: FileInformationClassLevel::FILE_BOTH_DIRECTORY_INFORMATION,
                initial_query: 1,
                path: "*".into(),
            },
        ))
        .unwrap();
    assert_eq!(decode_io_status(&resp).2, NtStatus::NOT_A_DIRECTORY);

    // Querying information on invalid handle returns UNSUCCESSFUL.
    let resp = backend
        .handle_drive_io_request(ServerDriveIoRequest::ServerDriveQueryInformationRequest(
            ServerDriveQueryInformationRequest {
                device_io_request: io_req(1, 999, 2),
                file_info_class_lvl: FileInformationClassLevel::FILE_BASIC_INFORMATION,
            },
        ))
        .unwrap();
    assert_eq!(decode_io_status(&resp).2, NtStatus::UNSUCCESSFUL);

    // Writing to invalid handle returns UNSUCCESSFUL.
    let resp = backend
        .handle_drive_io_request(ServerDriveIoRequest::DeviceWriteRequest(
            DeviceWriteRequest {
                device_io_request: io_req(1, 999, 3),
                offset: 0,
                write_data: b"x".to_vec(),
            },
        ))
        .unwrap();
    assert_eq!(decode_io_status(&resp).2, NtStatus::UNSUCCESSFUL);

    // Pending scard messages start empty.
    assert!(backend.take_pending_scard_messages().is_empty());
}

#[test]
fn resolve_path_denies_posix_traversal_absolute_paths_nul_and_drive_smuggling() {
    let drive = TempDrive::new("posix-traversal");

    for path in [
        "x/../../outside/evil.txt",
        "/etc/passwd",
        "x\0evil.txt",
        "C:/Windows/system32",
    ] {
        assert_eq!(
            resolve_path(&drive.root, path).unwrap_err(),
            NtStatus::ACCESS_DENIED,
            "{path:?} must be denied"
        );

        let response = create_req(
            1,
            path,
            DesiredAccess::GENERIC_READ,
            CreateDisposition::FILE_OPEN,
            CreateOptions::FILE_NON_DIRECTORY_FILE,
        );
        let mut backend = LuminaRdpdrBackend::new(vec![(1, drive.root.clone())]);
        let response = backend.handle_drive_io_request(response).unwrap();
        assert_eq!(decode_io_status(&response).2, NtStatus::ACCESS_DENIED);
    }
}

#[cfg(unix)]
#[test]
fn dangling_symlink_escape_is_denied_by_resolve_path_and_create() {
    let drive = TempDrive::new("dangling");
    let outside = TempDrive::new("dangling-outside");
    let missing_target = outside.root.join("missing-target");
    let link = drive.root.join("dangling-link");
    std::os::unix::fs::symlink(&missing_target, &link).unwrap();

    assert_eq!(
        resolve_path(&drive.root, "\\dangling-link").unwrap_err(),
        NtStatus::ACCESS_DENIED
    );

    let mut backend = LuminaRdpdrBackend::new(vec![(1, drive.root.clone())]);
    let response = backend
        .handle_drive_io_request(create_req(
            1,
            "\\dangling-link",
            DesiredAccess::GENERIC_READ,
            CreateDisposition::FILE_OPEN,
            CreateOptions::FILE_NON_DIRECTORY_FILE,
        ))
        .unwrap();
    assert_eq!(decode_io_status(&response).2, NtStatus::ACCESS_DENIED);
}

#[test]
fn huge_read_length_is_bounded() {
    let drive = TempDrive::new("bounded-read");
    fs::write(drive.root.join("file.txt"), vec![b'x'; 4096]).unwrap();
    let mut backend = LuminaRdpdrBackend::new(vec![(1, drive.root.clone())]);
    let response = backend
        .handle_drive_io_request(create_req(
            1,
            "\\file.txt",
            DesiredAccess::GENERIC_READ,
            CreateDisposition::FILE_OPEN,
            CreateOptions::FILE_NON_DIRECTORY_FILE,
        ))
        .unwrap();
    let (_, _, status, body) = decode_io_status(&response);
    assert_eq!(status, NtStatus::SUCCESS);
    let file_id = u32::from_le_bytes(body[0..4].try_into().unwrap());

    let response = backend
        .handle_drive_io_request(ServerDriveIoRequest::DeviceReadRequest(DeviceReadRequest {
            device_io_request: io_req(1, file_id, 99),
            length: u32::MAX,
            offset: 0,
        }))
        .unwrap();
    let (_, _, status, body) = decode_io_status(&response);
    assert_eq!(status, NtStatus::SUCCESS);
    let read_len = u32::from_le_bytes(body[0..4].try_into().unwrap()) as usize;
    assert_eq!(read_len, 4096);
    assert_eq!(body.len(), 4 + read_len);
}

#[cfg(unix)]
#[test]
fn rename_succeeds_when_backend_root_was_symlinked() {
    let actual = TempDrive::new("rename-actual");
    let link_parent = TempDrive::new("rename-link-parent");
    let symlink_root = link_parent.root.join("linked-root");
    std::os::unix::fs::symlink(&actual.root, &symlink_root).unwrap();
    fs::write(actual.root.join("before.txt"), b"payload").unwrap();

    let mut backend = LuminaRdpdrBackend::new(vec![(1, symlink_root)]);
    let response = backend
        .handle_drive_io_request(create_req(
            1,
            "\\before.txt",
            DesiredAccess::GENERIC_READ,
            CreateDisposition::FILE_OPEN,
            CreateOptions::FILE_NON_DIRECTORY_FILE,
        ))
        .unwrap();
    let (_, _, status, body) = decode_io_status(&response);
    assert_eq!(status, NtStatus::SUCCESS);
    let file_id = u32::from_le_bytes(body[0..4].try_into().unwrap());

    let response = backend
        .handle_drive_io_request(ServerDriveIoRequest::ServerDriveSetInformationRequest(
            ServerDriveSetInformationRequest {
                device_io_request: io_req(1, file_id, 100),
                set_buffer: FileInformationClass::Rename(FileRenameInformation {
                    replace_if_exists: Boolean::False,
                    file_name: "\\after.txt".into(),
                }),
            },
        ))
        .unwrap();
    assert_eq!(decode_io_status(&response).2, NtStatus::SUCCESS);
    assert!(!actual.root.join("before.txt").exists());
    assert_eq!(fs::read(actual.root.join("after.txt")).unwrap(), b"payload");
}

#[test]
fn open_handle_cap_rejects_the_513th_handle() {
    let drive = TempDrive::new("handle-cap");
    fs::write(drive.root.join("file.txt"), b"x").unwrap();
    let mut backend = LuminaRdpdrBackend::new(vec![(1, drive.root.clone())]);

    for index in 0..512 {
        let response = backend
            .handle_drive_io_request(create_req(
                1,
                "\\file.txt",
                DesiredAccess::GENERIC_READ,
                CreateDisposition::FILE_OPEN,
                CreateOptions::FILE_NON_DIRECTORY_FILE,
            ))
            .unwrap();
        assert_eq!(
            decode_io_status(&response).2,
            NtStatus::SUCCESS,
            "open {index} should fit in the cap"
        );
    }
    assert_eq!(backend.handles.len(), 512);

    let response = backend
        .handle_drive_io_request(create_req(
            1,
            "\\file.txt",
            DesiredAccess::GENERIC_READ,
            CreateDisposition::FILE_OPEN,
            CreateOptions::FILE_NON_DIRECTORY_FILE,
        ))
        .unwrap();
    assert_eq!(decode_io_status(&response).2, NtStatus::UNSUCCESSFUL);
    assert_eq!(backend.handles.len(), 512);
}

fn create_information(body: &[u8]) -> Information {
    Information::from_bits_retain(body[4])
}

#[test]
fn create_new_reports_creation_and_overwrite_reports_overwritten() {
    let drive = TempDrive::new("create-information");
    fs::write(drive.root.join("existing.txt"), b"original").unwrap();
    let mut backend = LuminaRdpdrBackend::new(vec![(1, drive.root.clone())]);

    let response = backend
        .handle_drive_io_request(create_req(
            1,
            "\\new.txt",
            DesiredAccess::GENERIC_READ | DesiredAccess::GENERIC_WRITE,
            CreateDisposition::FILE_CREATE,
            CreateOptions::FILE_NON_DIRECTORY_FILE,
        ))
        .unwrap();
    let (_, _, status, body) = decode_io_status(&response);
    assert_eq!(status, NtStatus::SUCCESS);
    assert_eq!(create_information(&body), Information::FILE_SUPERSEDED);
    assert!(drive.root.join("new.txt").exists());

    let response = backend
        .handle_drive_io_request(create_req(
            1,
            "\\existing.txt",
            DesiredAccess::GENERIC_READ | DesiredAccess::GENERIC_WRITE,
            CreateDisposition::FILE_OVERWRITE,
            CreateOptions::FILE_NON_DIRECTORY_FILE,
        ))
        .unwrap();
    let (_, _, status, body) = decode_io_status(&response);
    assert_eq!(status, NtStatus::SUCCESS);
    assert_eq!(create_information(&body), Information::FILE_OVERWRITTEN);
    assert_eq!(fs::read(drive.root.join("existing.txt")).unwrap(), b"");

    fs::write(drive.root.join("open.txt"), b"existing").unwrap();
    let response = backend
        .handle_drive_io_request(create_req(
            1,
            "\\open.txt",
            DesiredAccess::GENERIC_READ | DesiredAccess::GENERIC_WRITE,
            CreateDisposition::FILE_OVERWRITE_IF,
            CreateOptions::FILE_NON_DIRECTORY_FILE,
        ))
        .unwrap();
    let (_, _, status, body) = decode_io_status(&response);
    assert_eq!(status, NtStatus::SUCCESS);
    assert_eq!(create_information(&body), Information::FILE_OVERWRITTEN);
    assert_eq!(fs::read(drive.root.join("open.txt")).unwrap(), b"");

    let response = backend
        .handle_drive_io_request(create_req(
            1,
            "\\created-by-overwrite-if.txt",
            DesiredAccess::GENERIC_READ | DesiredAccess::GENERIC_WRITE,
            CreateDisposition::FILE_OVERWRITE_IF,
            CreateOptions::FILE_NON_DIRECTORY_FILE,
        ))
        .unwrap();
    let (_, _, status, body) = decode_io_status(&response);
    assert_eq!(status, NtStatus::SUCCESS);
    assert_ne!(u32::from_le_bytes(body[0..4].try_into().unwrap()), 0);
    assert_eq!(create_information(&body), Information::FILE_SUPERSEDED);
    assert!(drive.root.join("created-by-overwrite-if.txt").exists());
}

#[test]
fn missing_overwrite_does_not_create_parent_directories() {
    let drive = TempDrive::new("overwrite-no-parent");
    let mut backend = LuminaRdpdrBackend::new(vec![(1, drive.root.clone())]);
    let response = backend
        .handle_drive_io_request(create_req(
            1,
            "\\missing-parent\\file.txt",
            DesiredAccess::GENERIC_READ | DesiredAccess::GENERIC_WRITE,
            CreateDisposition::FILE_OVERWRITE,
            CreateOptions::FILE_NON_DIRECTORY_FILE,
        ))
        .unwrap();
    assert_eq!(decode_io_status(&response).2, NtStatus::NO_SUCH_FILE);
    assert!(!drive.root.join("missing-parent").exists());
}

#[test]
fn allocation_growth_is_rejected_without_changing_eof_while_eof_can_grow() {
    let drive = TempDrive::new("allocation-eof");
    fs::write(drive.root.join("file.txt"), [7u8; 100]).unwrap();
    let mut backend = LuminaRdpdrBackend::new(vec![(1, drive.root.clone())]);
    let response = backend
        .handle_drive_io_request(create_req(
            1,
            "\\file.txt",
            DesiredAccess::GENERIC_READ | DesiredAccess::GENERIC_WRITE,
            CreateDisposition::FILE_OPEN,
            CreateOptions::FILE_NON_DIRECTORY_FILE,
        ))
        .unwrap();
    let (_, _, status, body) = decode_io_status(&response);
    assert_eq!(status, NtStatus::SUCCESS);
    let file_id = u32::from_le_bytes(body[0..4].try_into().unwrap());

    for (completion, allocation, status, expected_len) in [
        (101u32, 128i64, NtStatus::NOT_SUPPORTED, 100u64),
        (102, 100, NtStatus::SUCCESS, 100),
        (103, 40, NtStatus::SUCCESS, 40),
    ] {
        let response = backend
            .handle_drive_io_request(ServerDriveIoRequest::ServerDriveSetInformationRequest(
                ServerDriveSetInformationRequest {
                    device_io_request: io_req(1, file_id, completion),
                    set_buffer: FileInformationClass::Allocation(FileAllocationInformation {
                        allocation_size: allocation,
                    }),
                },
            ))
            .unwrap();
        assert_eq!(decode_io_status(&response).2, status);
        assert_eq!(
            fs::metadata(drive.root.join("file.txt")).unwrap().len(),
            expected_len
        );
    }
    assert!(
        fs::read(drive.root.join("file.txt"))
            .unwrap()
            .iter()
            .all(|byte| *byte == 7)
    );

    let response = backend
        .handle_drive_io_request(ServerDriveIoRequest::ServerDriveSetInformationRequest(
            ServerDriveSetInformationRequest {
                device_io_request: io_req(1, file_id, 104),
                set_buffer: FileInformationClass::EndOfFile(FileEndOfFileInformation {
                    end_of_file: 128,
                }),
            },
        ))
        .unwrap();
    assert_eq!(decode_io_status(&response).2, NtStatus::SUCCESS);
    assert_eq!(
        fs::metadata(drive.root.join("file.txt")).unwrap().len(),
        128
    );
}
